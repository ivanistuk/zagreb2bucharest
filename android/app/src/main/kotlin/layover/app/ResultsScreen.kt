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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.Duration
import kotlin.math.roundToInt
import layover.Options
import layover.Step
import layover.Trip
import layover.rankTight

@Composable
fun ResultsScreen(model: LayoverViewModel, search: Search, title: String) {
    Scaffold(topBar = { BackBar(title, model::back) }) { insets ->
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
private fun Trips(model: LayoverViewModel, found: Search.Done, insets: PaddingValues) {
    var all by rememberSaveable { mutableStateOf(false) }
    val club = model.settings.wizzClub
    val hourValue = model.settings.hourValue
    val period = model.period
    val closer = model.closer
    val search = remember(found, closer, period) { found.with(closer, period) }
    val result = search.result
    val options = remember(result, club, hourValue) { Options(result.trips, hourValue.toDouble(), club) }
    val groups = remember(options, all) { options.ranked(all) }
    val tight = remember(result, club, hourValue) { rankTight(result.tight, result.trips, hourValue.toDouble(), club) }
    val looking = model.lookingAt.takeIf { period == null }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val unit = if (model.settings.form.weekendOnly) "weekend" else "week"

    val direction = LocalLayoutDirection.current
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = insets.calculateStartPadding(direction) + SIDE, end = insets.calculateEndPadding(direction) + SIDE,
            top = insets.calculateTopPadding() + 8.dp, bottom = insets.calculateBottomPadding() + 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (result.trips.isNotEmpty()) {
            item {
                Column {
                    SliderHeader("Worth paying to save an hour", euros(hourValue.toDouble()))
                    Slider(
                        hourValue, { v -> model.change { copy(hourValue = v.roundToInt().toFloat()) } }, valueRange = 0f..40f, colors = sliderColors(),
                        modifier = Modifier.semantics { contentDescription = "Worth paying to save an hour, for sorting" },
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!model.settings.form.cabinBag) FilterChip(club, { model.change { copy(wizzClub = !wizzClub) } }, { Text("Wizz Discount Club") })
                        FilterChip(all, { all = !all }, { Text("Show all ${options.best.size}") })
                    }
                }
            }
        } else if (search.finished && looking == null) {
            item { Text(if (tight.isEmpty()) "No trips found" else "Only tight trips found", style = MaterialTheme.typography.titleLarge) }
        }
        if (period == null && model.periods.size > 1) item(key = "periods") { Periods(model, result.trips, unit) }
        val progress = when {
            search.refreshing -> "Checking the prices again, up to a minute"
            search.finished -> looking?.let { lookingText(it, model.looks, model::isSearched) }
            period != null -> "Searching this $unit more closely, up to a minute"
            search.next == Step.TRAINS -> "Looking for trains, up to a minute"
            else -> "Trying longer ways, up to a minute"
        }
        if (progress != null) item(key = "progress") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(progress, color = muted)
            }
        }
        if (progress == null) item(key = "checked") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(result.checked?.text().orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = muted)
                TextButton(onClick = model::refresh) { Text("Refresh") }
            }
        }
        items(result.notes) { Text(it, style = MaterialTheme.typography.bodyMedium, color = muted) }
        for ((nights, trips) in groups) {
            if (groups.size > 1 || nights > 0) item(key = "nights $nights") {
                GroupHeader(if (nights == 0) "Without a night on the way" else "With ${nights(nights)} on the way", "Lodging isn't in the price".takeIf { nights > 0 })
            }
            trips(trips, "$nights") { trip -> TripCard(trip, club, trip.othersText(options.besides(trip))) { model.open(trip, result.checked) } }
        }
        if (tight.isNotEmpty()) {
            item(key = "tight") { GroupHeader("Tight, but cheaper or quicker", "Less time than you asked for. If you miss a flight, you pay for a new one yourself.") }
            trips(tight, "tight") { trip -> TripCard(trip, club) { model.open(trip, result.checked) } }
        }
        if ((result.trips + tight).any { it.byTrain }) item { TrainCredit() }
    }
}

/** Each trip has a key, so that the ones on screen stay there when others are added above them. */
private fun LazyListScope.trips(trips: List<Trip>, group: String, card: @Composable (Trip) -> Unit) {
    val same = mutableMapOf<String, Int>()
    val keys = trips.map { trip -> trip.key().let { key -> "$group $key ${same.merge(key, 1, Int::plus)}" } }
    itemsIndexed(trips, key = { i, _ -> keys[i] }) { _, trip -> card(trip) }
}

@Composable
private fun GroupHeader(title: String, detail: String?) {
    Column(Modifier.padding(top = 8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The lowest price of each weekend or week. */
@Composable
private fun Periods(model: LayoverViewModel, trips: List<Trip>, unit: String) {
    val club = model.settings.wizzClub
    val lowest = remember(trips, club, model.periods) {
        model.periods.map { period -> period to trips.filter { it.depart.toLocalDate() in period }.minByOrNull { it.price(club) } }
    }
    val best = lowest.mapNotNull { it.second }.minOfOrNull { it.price(club) }?.let(::euros)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GroupHeader("Lowest price of each $unit", if (model.periods.size <= MOST_LOOKS) "Tap one to see only its trips" else "Tap one for a closer search that can find better trips")
        LazyRow(Modifier.toTheEdges(), contentPadding = PaddingValues(horizontal = SIDE), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(lowest) { (period, trip) ->
                val isBest = trip != null && euros(trip.price(club)) == best
                Card(
                    onClick = { model.open(period) },
                    modifier = Modifier.semantics { if (isBest) stateDescription = "Lowest of all" },
                    colors = CardDefaults.cardColors(containerColor = if (isBest) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow),
                ) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Text(period.text(), style = MaterialTheme.typography.bodyMedium)
                        Text(trip?.priceText(club) ?: if (model.closer[period]?.finished == true) "none" else "none yet", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
}

/** The space at both sides of the list. */
private val SIDE = 20.dp

/** Lets a row scroll all the way to the edges of the list. */
private fun Modifier.toTheEdges() = layout { row, space ->
    val side = SIDE.roundToPx()
    val placed = row.measure(space.copy(minWidth = 0, maxWidth = space.maxWidth + 2 * side))
    layout(space.maxWidth, placed.height) { placed.place(-side, 0) }
}

@Composable
private fun TripCard(trip: Trip, club: Boolean, others: String? = null, onClick: () -> Unit) {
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
            if (others != null) Text(others, style = MaterialTheme.typography.bodySmall, color = muted)
            if (trip.squeezes.isNotEmpty() && trip.nights > 0) Text("${trip.nightsText()}, lodging not included", style = MaterialTheme.typography.bodySmall, color = muted)
            trip.squeezes.forEach { Text(it.text(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary) }
            trip.bookingText(club)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
            trip.taxiText()?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary) }
            trip.discountText(club)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
        }
    }
}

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
