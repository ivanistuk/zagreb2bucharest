package layover.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.Instant
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import layover.Options
import layover.Seats
import layover.Step
import layover.Trip
import layover.rankTight
import layover.scarcest
import layover.week

@Composable
fun ResultsScreen(model: LayoverViewModel, search: Search, period: Period?, title: String) {
    val messages = remember { SnackbarHostState() }
    Scaffold(
        snackbarHost = { SnackbarHost(messages) },
        // It's for the whole search, so it isn't there with only one weekend of it on screen.
        topBar = { BackBar(title, model::back) { if (search is Search.Done && period == null) WatchButton(model, messages) } },
    ) { insets ->
        when (search) {
            is Search.Running -> Middle(insets) {
                SkyLoading(Modifier.widthIn(max = 420.dp))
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
                Text(if (search.step == Step.TRAINS) "This can take up to two minutes" else "A new search takes 10 to 30 seconds", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            is Search.Failed -> Middle(insets) {
                Text("The search didn't work", style = MaterialTheme.typography.titleLarge)
                Text(search.message, textAlign = TextAlign.Center)
                Button(onClick = { model.start() }) { Text("Try again") }
            }
            is Search.Done -> Trips(model, search, period, insets)
        }
    }
}

/** Turns the messages about cheaper weekends or weeks on and off. */
@Composable
private fun WatchButton(model: LayoverViewModel, notes: SnackbarHostState) {
    val scope = rememberCoroutineScope()
    val allowed = messagesAllowed()
    val watched = model.isWatched && allowed
    val unit = if (model.periods.size > 1) "a ${model.unit}" else "this ${model.unit}"
    val held = heldBack()
    val change = messageSwitch(allowed, notes) { on ->
        model.watchSearch(on)
        notes.currentSnackbarData?.dismiss()
        if (on) scope.launch {
            val then = if (held != null) "But your phone seems to hold the checks back." else "The phone checks about once a day."
            val pressed = notes.showSnackbar("You get a message when $unit is at least €$WORTH_TELLING cheaper than when you last looked. $then", held?.short, duration = SnackbarDuration.Long)
            if (pressed == SnackbarResult.ActionPerformed) held?.help()
        }
    }
    IconButton(onClick = { change(!watched) }) {
        Icon(
            painterResource(if (watched) R.drawable.ic_bell else R.drawable.ic_bell_border),
            contentDescription = if (watched) "No more messages when $unit gets cheaper" else "Tell me when $unit gets cheaper",
        )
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
private fun Trips(model: LayoverViewModel, found: Search.Done, period: Period?, insets: PaddingValues) {
    var all by rememberSaveable { mutableStateOf(false) }
    var sorting by rememberSaveable { mutableStateOf(false) }
    val club = model.settings.wizzClub
    val hourValue = model.settings.hourValue
    val closer = model.closer
    val search = remember(found, closer, period) { found.with(closer, period) }
    val result = search.result
    val options = remember(result, club, hourValue) { Options(result.trips, hourValue.toDouble(), club) }
    val groups = remember(options) { options.ranked(all = false) }
    val rest = remember(options, all) { if (all) options.ranked(all = true).mapValues { (nights, trips) -> trips - groups[nights].orEmpty().toSet() } else emptyMap() }
    val tight = remember(result, club, hourValue) { rankTight(result.tight, result.trips, hourValue.toDouble(), club) }
    val looking = model.lookingAt.takeIf { period == null }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val unit = model.unit

    // The searches come first, because all of it at once would be too much for Kiwi.
    val first = remember(groups) { groups.values.flatMap { it.take(COUNTED) } }
    val ready = search.finished && model.lookingAt == null
    LaunchedEffect(first, result.checked, ready) {
        if (!ready) return@LaunchedEffect
        delay(500) // the order changes while you move the slider
        model.countSeats(first, result.checked)
    }

    val direction = LocalLayoutDirection.current
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = insets.calculateStartPadding(direction) + SIDE, end = insets.calculateEndPadding(direction) + SIDE,
            top = insets.calculateTopPadding() + 8.dp, bottom = insets.calculateBottomPadding() + 24.dp,
        ),
    ) {
        if (period == null && model.periods.size > 1) part("periods") { Periods(model, result.trips, unit) }
        if (result.trips.isNotEmpty()) {
            part("sorting") {
                Column {
                    val worth = euros(hourValue.toDouble())
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(sorting, { sorting = !sorting }, { Text("$worth an hour") }, Modifier.semantics { contentDescription = "$worth worth paying to save an hour, change" })
                        if (!model.settings.form.cabinBag) FilterChip(club, { model.change { copy(wizzClub = !wizzClub) } }, { Text("Wizz Club") })
                        FilterChip(all, { all = !all }, { Text("All ${options.best.size}") }, Modifier.semantics { contentDescription = "Show all ${options.best.size} trips" })
                    }
                    AnimatedVisibility(sorting) {
                        Column(Modifier.padding(top = 8.dp)) {
                            SliderHeader("Worth paying to save an hour", worth)
                            RouteSlider(hourValue, { v -> model.change { copy(hourValue = v.roundToInt().toFloat()) } }, 0f..40f, 0, "Worth paying to save an hour, for sorting")
                        }
                    }
                }
            }
        } else if (search.finished && looking == null) {
            part { Text(if (tight.isEmpty()) "No trips found" else "Only tight trips found", style = MaterialTheme.typography.titleLarge) }
        }
        val progress = when {
            search.refreshing -> "Checking the prices again, up to a minute"
            search.finished -> looking?.let { lookingText(it, model.looks, model::isSearched) }
            period != null -> "Searching this $unit more closely, up to a minute"
            search.next == Step.TRAINS -> "Looking for trains, up to a minute"
            else -> "Trying longer ways, up to a minute"
        }
        if (progress != null) part("progress") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(progress, color = muted)
            }
        }
        if (progress == null) part("checked") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(result.checked?.text().orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = muted)
                TextButton(onClick = model::refresh) { Text("Refresh") }
            }
        }
        for (note in result.notes) part { Text(note, style = MaterialTheme.typography.bodyMedium, color = muted) }
        for ((nights, trips) in groups) {
            if (groups.size > 1 || nights > 0) part("nights $nights") {
                GroupHeader(if (nights == 0) "Without a night on the way" else "With ${nights(nights)} on the way", "Lodging isn't in the price".takeIf { nights > 0 })
            }
            trips(trips, "$nights") { trip ->
                val besides = options.besides(trip)
                TripCard(trip, club, model.counted(trip).scarcest?.seats, trip.savedText(besides, model::isSaved), trip.othersText(besides)) { model.open(trip, result.checked) }
            }
            // Those that another one beats don't need a picture.
            val others = rest[nights].orEmpty()
            if (others.isNotEmpty()) {
                part("others $nights") { GroupHeader(if (others.size == 1) "1 other" else "${others.size} others, best first", others.stayText().takeIf { nights > 0 }) }
                trips(others, "others $nights", joined = true) { trip ->
                    TripRow(trip, club, trip.savedText(options.besides(trip), model::isSaved), first = trip === others.first(), last = trip === others.last()) { model.open(trip, result.checked) }
                }
            }
        }
        if (tight.isNotEmpty()) {
            part("tight") { GroupHeader("Tight, but cheaper or quicker", "Less time than you asked for. If you miss a flight, you pay for a new one yourself.") }
            trips(tight, "tight") { trip -> TripCard(trip, club, model.counted(trip).scarcest?.seats, trip.savedText(emptyList(), model::isSaved)) { model.open(trip, result.checked) } }
        }
        if ((result.trips + tight).any { it.byTrain }) part { TrainCredit() }
    }
}

/** Each trip has a key, so that the ones on screen stay there when others are added above them. There's no space between [joined] ones. */
private fun LazyListScope.trips(trips: List<Trip>, group: String, joined: Boolean = false, card: @Composable (Trip) -> Unit) {
    val same = mutableMapOf<String, Int>()
    val keys = trips.map { trip -> trip.key().let { key -> "$group $key ${same.merge(key, 1, Int::plus)}" } }
    itemsIndexed(trips, key = { i, _ -> keys[i] }) { i, trip -> Box(Modifier.padding(bottom = if (joined && i < trips.lastIndex) 0.dp else SPACE)) { card(trip) } }
}

/** How many trips of each group say how many seats are left without being opened. */
private const val COUNTED = 3

/** Between the parts of the list. */
private val SPACE = 12.dp

private fun LazyListScope.part(key: Any? = null, content: @Composable () -> Unit) = item(key) { Box(Modifier.padding(bottom = SPACE)) { content() } }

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
    val seen = model.seen
    val before = lowest.map { (period, trip) -> seen?.lows?.get(period.start.week)?.was(trip?.price(club), Instant.now()) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GroupHeader("Lowest price of each $unit", if (model.periods.size <= MOST_LOOKS) "Tap one to see only its trips" else "Tap one for a closer search that can find better trips")
        // Up to four fill the row, so that all of them are in sight.
        val shown = lowest.size.coerceIn(2, 4)
        val width = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() - SIDE * 2 - GAP * (shown - 1) } / shown
        LazyRow(Modifier.toTheEdges(), contentPadding = PaddingValues(horizontal = SIDE), horizontalArrangement = Arrangement.spacedBy(GAP)) {
            itemsIndexed(lowest) { i, (period, trip) ->
                val isBest = trip != null && euros(trip.price(club)) == best
                Card(
                    onClick = { model.open(period) },
                    shape = RoundedCornerShape(14.dp), modifier = Modifier.widthIn(min = width).semantics { if (isBest) stateDescription = "Lowest of all" },
                    colors = CardDefaults.cardColors(containerColor = if (isBest) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow),
                ) {
                    Column(Modifier.padding(horizontal = 6.dp, vertical = 10.dp).align(Alignment.CenterHorizontally), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(period.text(), style = MaterialTheme.typography.labelSmall, softWrap = false)
                        if (trip != null) PriceText(trip, club, MaterialTheme.typography.titleLarge, short = true)
                        else Text(if (model.closer[period]?.finished == true) "none" else "none yet", style = MaterialTheme.typography.titleLarge, softWrap = false)
                        // All of them stay as high as each other.
                        if (before.any { it != null }) Text(before[i].orEmpty(), style = MaterialTheme.typography.labelSmall, softWrap = false)
                    }
                }
            }
        }
    }
}

/** The space at both sides of the list. */
private val SIDE = 20.dp
private val GAP = 6.dp

/** Lets a row scroll all the way to the edges of the list. */
private fun Modifier.toTheEdges() = layout { row, space ->
    val side = SIDE.roundToPx()
    val placed = row.measure(space.copy(minWidth = 0, maxWidth = space.maxWidth + 2 * side))
    layout(space.maxWidth, placed.height) { placed.place(-side, 0) }
}

@Composable
private fun TripCard(trip: Trip, club: Boolean, seats: Seats?, saved: String?, others: String? = null, onClick: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Card(onClick, Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        TripHead(trip) {
            PriceText(trip, club, MaterialTheme.typography.headlineLarge)
            Text(trip.travelTime.short() + if (trip.travelTime < trip.elapsed) " travelling" else "", style = MaterialTheme.typography.bodySmall, color = muted)
        }
        Column(Modifier.animateContentSize().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) { // the seats take a moment to find out
            if (saved != null) SavedMark(saved)
            Text("${trip.summary()}, ${trip.route()}", style = MaterialTheme.typography.bodyMedium)
            trip.changeTexts().forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
            if (others != null) Text(others, style = MaterialTheme.typography.bodySmall, color = muted)
            if (trip.squeezes.isNotEmpty() && trip.nights > 0) Text("${trip.nightsText()}, lodging not included", style = MaterialTheme.typography.bodySmall, color = muted)
            trip.shortNightsText()?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
            trip.expectedText()?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
            if (seats != null) SeatsLeft(seats)
            trip.squeezes.forEach { Text(it.text(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
            trip.bookingText(club)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
            listOfNotNull(trip.permitText(), trip.airportRideText(), trip.taxiText()).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
            trip.discountText(club)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
        }
    }
}

/** One of several short rows, which look like one card from the [first] to the [last]. */
@Composable
private fun TripRow(trip: Trip, club: Boolean, saved: String?, first: Boolean, last: Boolean, onClick: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val (top, bottom) = (if (first) 20.dp else 0.dp) to if (last) 20.dp else 0.dp
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(top, top, bottom, bottom)).background(MaterialTheme.colorScheme.surfaceContainerLow).clickable(role = Role.Button, onClick = onClick)) {
        if (!first) HorizontalDivider(Modifier.padding(start = 16.dp))
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(trip.whenText(), style = MaterialTheme.typography.titleMedium)
                if (saved != null) SavedMark(saved)
                Text("${trip.summary()}, ${trip.route()}", style = MaterialTheme.typography.bodySmall, color = muted)
                listOfNotNull(trip.shortNightsText(), trip.expectedText()).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
            }
            Column(horizontalAlignment = Alignment.End) {
                PriceText(trip, club, MaterialTheme.typography.titleLarge)
                Text(trip.travelTime.short(), style = MaterialTheme.typography.bodySmall, color = muted)
            }
        }
    }
}
