package layover.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.Duration
import kotlin.math.roundToInt
import layover.Step
import layover.Trip
import layover.rank

@Composable
fun ResultsScreen(model: LayoverViewModel, search: Search, route: String) {
    Scaffold(topBar = { BackBar(route, model::back) }) { insets ->
        when (search) {
            is Search.Running -> Middle(insets) {
                CircularProgressIndicator()
                Text(
                    when (search.step) {
                        Step.CITIES -> "Finding cities within reach…"
                        Step.FLIGHTS -> "Comparing flights from each city…"
                        Step.BUSES -> "Matching buses with the best flights…"
                        Step.LONGER -> "Nothing found so far, trying longer ways…"
                        Step.TRAINS -> "Nothing found so far, looking for trains…"
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                Text("A new search takes 10 to 30 seconds", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            is Search.Failed -> Middle(insets) {
                Text("The search didn't work", style = MaterialTheme.typography.titleLarge)
                Text(search.message, textAlign = TextAlign.Center)
                Button(onClick = { model.start() }) { Text("Try again") }
            }
            is Search.Done -> Trips(model, search, insets)
        }
    }
}

@Composable
private fun Middle(insets: PaddingValues, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(insets).padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally,
    ) { content() }
}

@Composable
private fun Trips(model: LayoverViewModel, search: Search.Done, insets: PaddingValues) {
    var all by rememberSaveable { mutableStateOf(false) }
    val club = model.settings.wizzClub
    val hourValue = model.settings.hourValue
    val groups = remember(search, all, club, hourValue) { rank(search.result.trips, hourValue.toDouble(), club, all) }

    val direction = LocalLayoutDirection.current
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = insets.calculateStartPadding(direction) + 20.dp, end = insets.calculateEndPadding(direction) + 20.dp,
            top = insets.calculateTopPadding() + 8.dp, bottom = insets.calculateBottomPadding() + 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (search.result.trips.isEmpty()) {
            item { Text("No trips found", style = MaterialTheme.typography.titleLarge) }
        } else {
            item {
                Column {
                    SliderHeader("Worth paying to save an hour", euros(hourValue.toDouble()))
                    Slider(
                        hourValue, { v -> model.change { copy(hourValue = v.roundToInt().toFloat()) } }, valueRange = 0f..40f, colors = sliderColors(),
                        modifier = Modifier.semantics { contentDescription = "Worth paying to save an hour, for sorting" },
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!model.settings.form.cabinBag) FilterChip(club, { model.change { copy(wizzClub = !wizzClub) } }, { Text("Wizz Discount Club") })
                        FilterChip(all, { all = !all }, { Text("Show all ${search.result.trips.size}") })
                    }
                }
            }
        }
        val progress = when {
            search.refreshing -> "Checking the prices again, up to a minute"
            search.next == Step.TRAINS -> "Looking for trains, up to a minute"
            search.next != null -> "Trying longer ways, up to a minute"
            else -> null
        }
        if (progress != null) item(key = "progress") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(progress, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (progress == null) item(key = "checked") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(search.result.checked?.text().orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = model::refresh) { Text("Refresh") }
            }
        }
        items(search.result.notes) { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        for ((nights, trips) in groups) {
            if (groups.size > 1 || nights > 0) item(key = "nights $nights") {
                Column(Modifier.padding(top = 8.dp)) {
                    Text(if (nights == 0) "Without a night on the way" else "With ${nights(nights)} on the way", style = MaterialTheme.typography.titleMedium)
                    if (nights > 0) Text("Lodging isn't in the price", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(trips) { trip -> TripCard(trip, club) { model.open(trip) } }
        }
        if (search.result.trips.any { it.byTrain }) item { TrainCredit() }
    }
}

@Composable
private fun TripCard(trip: Trip, club: Boolean, onClick: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Card(onClick, Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(trip.priceText(club), Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Text(trip.travelTime.short() + if (trip.nights > 0) " travelling" else "", style = MaterialTheme.typography.titleMedium)
            }
            RouteBar(trip)
            Text("${trip.depart.dayAndTime()}$NBSP– ${trip.arrivalLabel()}", style = MaterialTheme.typography.bodyLarge)
            Text("${trip.summary()}, ${trip.route()}", style = MaterialTheme.typography.bodyMedium, color = muted)
            trip.bookingText(club)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
            trip.taxiText()?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary) }
            trip.discountText(club)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
        }
    }
}

private fun Trip.arrivalLabel(): String =
    if (arrive.toLocalDate() == depart.toLocalDate()) arrive.time() else arrive.dayAndTime()

/** The trip drawn to scale: bus, flight, and the time in between. */
@Composable
private fun RouteBar(trip: Trip) {
    val colors = LocalRouteColors.current
    val parts = buildList {
        var last = trip.depart
        for (leg in trip.legs) {
            add(colors.pause to Duration.between(last, leg.depart))
            if (leg.segments.size > 1) {
                leg.segments.forEachIndexed { i, s ->
                    if (i > 0) add(colors.pause to Duration.between(leg.segments[i - 1].arrive, s.depart))
                    add(colors.of(leg.mode) to Duration.between(s.depart, s.arrive))
                }
            } else {
                add(colors.of(leg.mode) to leg.duration)
            }
            last = leg.arrive
        }
    }.filter { it.second > Duration.ZERO }
    Row(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).clearAndSetSemantics {}) {
        for ((color, time) in parts) {
            // A stay of a night or more would squeeze the travel out of view.
            Box(Modifier.weight(minOf(time.toMinutes(), 600).toFloat()).fillMaxHeight().background(color))
        }
    }
}
