package layover.app

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.DateRangePickerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import layover.City
import layover.Query
import layover.SourceException
import layover.scarcest

private enum class Picking { FROM, TO, DATES }

@Composable
fun SearchScreen(model: LayoverViewModel) {
    val form = model.settings.form
    val scroll = rememberScrollState()
    var picking by rememberSaveable { mutableStateOf<Picking?>(null) }

    // Also when coming back to this screen, not only to the app.
    var now by remember { mutableStateOf(Instant.now()) }
    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        now = Instant.now()
        model.checkSaved()
        model.checkVersion()
    }
    // The sky as it is now where you start.
    val mood = remember(now, form.from) { sunAt(now, form.from?.lat ?: 46.0, form.from?.lon ?: 16.0).mood() }
    val horizon = rememberHorizon(scroll, mood)

    Pages(picking?.takeIf { it != Picking.DATES }, { if (it == null) 0 else 1 }) { end ->
        if (end == null) SearchPage(model, scroll, horizon, mood, onPick = { picking = it })
        else CityScreen(if (end == Picking.FROM) "From" else "To", model.settings.known(from = end == Picking.FROM), model::findCities, onClose = { picking = null }) { place ->
            model.edit { if (end == Picking.FROM) copy(from = place) else copy(to = place) }
            picking = null
        }
    }

    if (picking == Picking.DATES) {
        DatesDialog(form.startDate, form.endDate, onClose = { picking = null }) { start, end ->
            model.edit { copy(start = start.toString(), end = end.toString()) }
            picking = null
        }
    }
}

@Composable
private fun SearchPage(model: LayoverViewModel, scroll: ScrollState, horizon: Horizon, mood: Mood, onPick: (Picking) -> Unit) {
    val form = model.settings.form
    Scaffold(bottomBar = { FindBar(enabled = form.from != null && form.to != null && form.from != form.to) { model.start() } }) { insets ->
        val sides = insets.sides()
        Column(Modifier.fillMaxSize().padding(bottom = insets.calculateBottomPadding())) {
            SkyBar(horizon) { Spacer(Modifier.fillMaxWidth().height(insets.calculateTopPadding())) }
            Column(Modifier.verticalScroll(scroll)) {
                val saved = model.savedTrips.isNotEmpty()
                Scene(mood, View.BUS, sides, Modifier.scene(horizon, 0, mood, View.BUS)) {
                    Text(if (saved) "Saved trips" else "Where to?", Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp), style = MaterialTheme.typography.headlineLarge)
                }
                Column(Modifier.padding(sides).padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    model.updates.release?.let { UpdatePanel(it, model.updates.progress, model.updates.problem, model::installUpdate) }
                    if (saved) {
                        SavedTrips(model)
                        Text("Where to?", style = MaterialTheme.typography.headlineMedium)
                    }
                    SearchForm(model, onPick)
                }
            }
        }
    }
}

@Composable
private fun SearchForm(model: LayoverViewModel, onPick: (Picking) -> Unit) {
    val form = model.settings.form

    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                PlaceRow("From", form.from, start = true) { onPick(Picking.FROM) }
                PlaceRow("To", form.to, start = false) { onPick(Picking.TO) }
            }
            IconButton(onClick = { model.edit { copy(from = to, to = from) } }, Modifier.padding(horizontal = 8.dp)) {
                Icon(painterResource(R.drawable.ic_swap), contentDescription = "Swap from and to")
            }
        }
    }

    Panel {
        Field("Dates", "${form.startDate.short()} – ${form.endDate.short()}", "Leave and arrive within these days", Modifier.clickable(role = Role.Button) { onPick(Picking.DATES) })
        HorizontalDivider(Modifier.padding(start = 16.dp))
        SwitchRow("Weekends only", "Friday from 16:00 to Sunday", form.weekendOnly) { model.edit { copy(weekendOnly = it) } }
    }

    Options(model)

    // Those with messages come first and stay, so that you can turn them off.
    val watched = if (messagesAllowed()) model.watchedSearches.map { it.fromToday() } else emptyList()
    val searches = watched + model.settings.recent.filter { it.fromToday() !in watched }
    if (searches.isNotEmpty()) {
        Text("Recent searches", style = MaterialTheme.typography.titleMedium)
        Panel {
            searches.forEachIndexed { i, search ->
                if (i > 0) HorizontalDivider(Modifier.padding(start = 16.dp))
                Row(Modifier.clickable(role = Role.Button) { model.start(search) }) {
                    Field(null, search.route, search.describe(set = form), Modifier.weight(1f))
                    if (i < watched.size) Box(Modifier.padding(top = 12.dp, end = 16.dp)) { Bell(MaterialTheme.colorScheme.onSurfaceVariant, "You get a message when it gets cheaper") }
                }
            }
        }
    }
}

/** What you rarely change, in short, and all of it after a tap. */
@Composable
private fun Options(model: LayoverViewModel) {
    // Before the first search, you should know what there is.
    var open by rememberSaveable { mutableStateOf(model.settings.recent.isEmpty()) }
    val turn by animateFloatAsState(if (open) 180f else 0f, label = "arrow")
    val view = remember { BringIntoViewRequester() }
    var tapped by remember { mutableStateOf(false) }
    LaunchedEffect(open) {
        if (!open || !tapped) return@LaunchedEffect
        withFrameNanos {} // until they have their place, which may be below the edge of the screen
        view.bringIntoView()
    }
    Column(Modifier.bringIntoViewRequester(view)) {
        Panel {
            Row(
                Modifier.clickable(onClickLabel = if (open) "Hide them" else "Change them", role = Role.Button) { open = !open; tapped = true }.semantics { stateDescription = if (open) "Open" else "Closed" },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // What they are set to is right below when they're open.
                if (open) Field(null, "Options", null, Modifier.weight(1f))
                else Field("Options", model.settings.optionsTitle(), model.settings.optionsText(model.hasTrains), Modifier.weight(1f))
                Icon(painterResource(R.drawable.ic_expand), contentDescription = null, Modifier.padding(end = 20.dp).rotate(turn))
            }
        }
        AnimatedVisibility(open, enter = fadeIn()) {
            Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) { AllOptions(model) }
        }
    }
}

@Composable
private fun AllOptions(model: LayoverViewModel) {
    val form = model.settings.form

    Panel {
        Column(Modifier.padding(16.dp)) {
            SliderHeader("Nights on the way", nightsLabel(form.minNights, form.maxNights))
            RouteRangeSlider(
                form.minNights.toFloat(), form.maxNights.toFloat(),
                { low, high -> model.edit { copy(minNights = low.roundToInt(), maxNights = high.roundToInt()) } }, 0f..5f, 4, "Nights on the way",
            )
            val ride = if (model.hasTrains && form.trains) "Longest bus or train ride" else "Longest bus ride"
            SliderHeader(ride, hoursLabel(form.maxRideHours))
            RouteSlider(form.maxRideHours, { v -> model.edit { copy(maxRideHours = (v * 2).roundToInt() / 2f) } }, 1f..12f, 21, ride)
            val airport = model.settings.airportMinutes
            SliderHeader("At the airport before a flight", Duration.ofMinutes(airport.toLong()).short())
            RouteSlider(
                airport.toFloat(), { v -> model.change { copy(airportMinutes = (v / 15).roundToInt() * 15) } }, 60f..180f, 7,
                "At the airport before a flight",
            )
            Text(
                "Changing between separate flights takes at least ${Duration.ofMinutes(Query.timeToChange(airport.toLong())).short()}, in case the first one is late, and " +
                    "${Duration.ofMinutes(Query.timeToChange(airport.toLong(), inUk = true)).short()} in the UK, for passport control. Much better trips with less time are listed separately.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (model.hasTrains) {
            HorizontalDivider(Modifier.padding(start = 16.dp))
            val night = if (form.avoidNight) "" else " Night trains may take longer than your limit."
            SwitchRow("Trains", "Real times, but most prices are estimates.$night", form.trains) { model.edit { copy(trains = it) } }
        }
        HorizontalDivider(Modifier.padding(start = 16.dp))
        SwitchRow("No night travel", "Nothing on the move from 1:00 to 5:00, not even on the way to an airport", form.avoidNight) {
            model.edit { copy(avoidNight = it) }
        }
    }

    Panel {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Adults", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            StepButton("−", "One adult fewer", form.adults > 1) { model.edit { copy(adults = adults - 1) } }
            Text("${form.adults}", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleMedium)
            StepButton("+", "One adult more", form.adults < 9) { model.edit { copy(adults = adults + 1) } }
        }
        HorizontalDivider(Modifier.padding(start = 16.dp))
        SwitchRow("Cabin bag", "Flight prices with one for each adult, not just a small bag under the seat", form.cabinBag) {
            model.edit { copy(cabinBag = it) }
        }
        HorizontalDivider(Modifier.padding(start = 16.dp))
        val club = if (form.cabinBag) "Not counted with a cabin bag, because Kiwi doesn't say how much of the price is the fare"
        else "€10 off Wizz Air fares from €29.99, for you and one companion"
        SwitchRow("Wizz Discount Club", club, model.settings.wizzClub) {
            model.change { copy(wizzClub = it) }
        }
    }
}

/** Always in reach, however far down the form you are. */
@Composable
private fun FindBar(enabled: Boolean, onClick: () -> Unit) {
    Column {
        HorizontalDivider()
        Button(
            onClick,
            Modifier.windowInsetsPadding(ScaffoldDefaults.contentWindowInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                .padding(horizontal = 20.dp, vertical = 12.dp).fillMaxWidth().height(52.dp),
            enabled = enabled,
        ) { Text("Find trips", style = MaterialTheme.typography.titleMedium) }
    }
}

/** The saved trips at today's prices. Those that leave first are at the top. */
@Composable
private fun SavedTrips(model: LayoverViewModel) {
    val trips = model.savedTrips
    val club = model.settings.wizzClub
    val allowed = messagesAllowed()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    var all by rememberSaveable { mutableStateOf(false) }
    val now = Instant.now()
    // Only the next one has a picture, or the search would be far down.
    val next = trips.find { it.trip.arrive.toInstant() > now }
    val routes = trips.map { it.route }.distinct().size
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Panel {
            trips.take(if (all) trips.size else FEW_SAVED).forEachIndexed { i, saved ->
                if (i > 0) HorizontalDivider(Modifier.padding(start = 16.dp))
                SavedRow(saved, club, saved.watched && allowed, now, picture = saved === next, route = routes > 1) { model.open(saved) }
            }
            if (trips.size > FEW_SAVED) TextButton(onClick = { all = !all }, Modifier.padding(horizontal = 4.dp)) { Text(if (all) "Show fewer" else "Show ${trips.size - FEW_SAVED} more") }
        }
        val checked = trips.filter { !it.hasLeft(now) }.mapNotNull { it.checked }
        if (checked.isEmpty() && !model.checking) return@Column
        val times = if (checked.isEmpty()) "" else (checked.min()..checked.max()).text()
        // As high as with the button, so that nothing moves when that comes back.
        Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (model.checking) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Text(
                if (model.checking) "Checking the prices again" else model.checkProblem?.let { "The prices couldn't be checked again. $it" } ?: times,
                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = muted,
            )
            if (!model.checking) TextButton(onClick = { model.checkSaved(all = true) }) { Text("Check now") }
        }
    }
}

/** How many saved trips fit above the search without getting in its way. */
private const val FEW_SAVED = 3

/** A trip with its [picture], or else a short row. That only names the [route] if it isn't the same for all. */
@Composable
private fun SavedRow(saved: SavedTrip, club: Boolean, watched: Boolean, now: Instant, picture: Boolean, route: Boolean, onClick: () -> Unit) {
    val trip = saved.trip
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val news = trip.leftText(now)?.let { listOf(News(it)) } ?: saved.news(club)
    val seats = trip.scarcest?.seats?.takeIf { saved.missing == null && !saved.hasLeft(now) }
    val expected = trip.expectedText()?.takeIf { saved.missing == null && !saved.hasLeft(now) }
    val prices = saved.history()
    if (!picture) return Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(trip.whenText(), style = MaterialTheme.typography.titleMedium)
            if (route) Text(saved.route, style = MaterialTheme.typography.bodyMedium)
            Text("${trip.summary()}, ${trip.route()}", style = MaterialTheme.typography.bodySmall, color = muted)
            news.forEach { Text(it.text, style = MaterialTheme.typography.bodySmall, color = it.color) }
            if (expected != null) Text(expected, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            if (seats != null) SeatsLeft(seats)
        }
        if (watched) Bell(muted)
        if (saved.missing == null) Column(horizontalAlignment = Alignment.End) {
            PriceText(trip, club, MaterialTheme.typography.titleLarge)
            if (prices.move(club)) PriceLine(prices, club, Modifier.padding(top = 4.dp).size(64.dp, 20.dp))
        }
    }
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)) {
        TripHead(trip) {
            if (saved.missing != null) return@TripHead
            PriceText(trip, club, MaterialTheme.typography.headlineLarge)
            if (prices.move(club)) PriceLine(prices, club, Modifier.padding(top = 4.dp).size(80.dp, 24.dp))
        }
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(saved.route, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (watched) Bell(muted)
            }
            Text("${trip.summary()}, ${trip.route()}", style = MaterialTheme.typography.bodyMedium)
            news.forEach { Text(it.text, style = MaterialTheme.typography.bodySmall, color = it.color) }
            if (expected != null) Text(expected, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            if (seats != null) SeatsLeft(seats)
        }
    }
}

@Composable
private fun Bell(color: Color, description: String = "You get a message when the price changes") =
    Icon(painterResource(R.drawable.ic_bell), description, Modifier.padding(top = 3.dp).size(18.dp), tint = color)

@Composable
fun Panel(content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) { content() }
}

/** One end of the route, with its half of the line between the two. */
@Composable
private fun PlaceRow(label: String, place: Place?, start: Boolean, onClick: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val color = MaterialTheme.colorScheme.onSurface
    val dots = MaterialTheme.colorScheme.outline
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).routeEnd(start, color, dots, MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(start = 52.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
    ) {
        Column {
            Text(label, style = MaterialTheme.typography.labelMedium, color = muted)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(place?.name ?: "Choose a city", Modifier.alignByBaseline(), style = MaterialTheme.typography.titleLarge)
                if (place != null) Text(country(place.country), Modifier.alignByBaseline(), style = MaterialTheme.typography.bodyMedium, color = muted)
            }
        }
    }
}

@Composable
private fun Field(label: String?, value: String, detail: String?, modifier: Modifier) {
    // Its parts stay whole unless one is wider than the line, as with large text.
    var broken by remember(detail) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        if (label != null) Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium)
        if (detail != null) Text(
            if (broken) detail.breakable() else detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            onTextLayout = { text -> if (!broken) broken = (0 until text.lineCount - 1).any { detail[text.getLineEnd(it) - 1] != ' ' } },
        )
    }
}

@Composable
fun SwitchRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
fun SliderHeader(title: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Text(value, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun RowScope.StepButton(sign: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalIconButton(onClick, enabled = enabled, modifier = Modifier.semantics { contentDescription = description }) {
        Text(sign, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun CityScreen(label: String, known: List<Place>, find: suspend (String) -> List<City>, onClose: () -> Unit, onPick: (Place) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    var found by remember { mutableStateOf(emptyList<Place>()) }
    var message by remember { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }

    BackHandler(onBack = onClose)
    LaunchedEffect(Unit) { focus.requestFocus() }
    LaunchedEffect(text) {
        message = null
        if (text.trim().length < 2) {
            found = emptyList()
            return@LaunchedEffect
        }
        delay(300) // wait for a pause in typing
        try {
            found = find(text.trim()).map(Place::of)
            if (found.isEmpty()) message = "No place found. Try its local name."
        } catch (e: SourceException) {
            found = emptyList()
            message = e.advice()
        }
    }

    Scaffold(topBar = { BackBar(label, onClose) }) { insets ->
        Column(Modifier.padding(insets).consumeWindowInsets(insets).imePadding().padding(horizontal = 20.dp)) {
            OutlinedTextField(
                text, { text = it }, Modifier.fillMaxWidth().focusRequester(focus), placeholder = { Text("City, village or island") }, singleLine = true, shape = RoundedCornerShape(14.dp),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, autoCorrectEnabled = false),
            )
            message?.let { Text(it, Modifier.padding(top = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            val places = if (text.isBlank()) known else found
            if (text.isBlank() && known.isNotEmpty()) Text(
                "From your recent searches", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LazyColumn(Modifier.padding(top = 8.dp)) {
                items(places, key = { it.id }) { city ->
                    Column(Modifier.fillMaxWidth().clickable { onPick(city) }.heightIn(min = 56.dp).padding(vertical = 10.dp)) {
                        Text(city.name, style = MaterialTheme.typography.bodyLarge)
                        Text(country(city.country), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private fun millis(day: LocalDate) = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
private fun day(millis: Long) = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()

/** Weeks start on Monday, whatever the phone's language, just as the rest of the app is in English everywhere. */
@OptIn(ExperimentalMaterial3Api::class)
private fun calendar(start: Long?, end: Long?): DateRangePickerState {
    val today = LocalDate.now()
    return DateRangePickerState(
        Locale.UK, start, end, start, today.year..today.year + 1,
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = day(utcTimeMillis) in today..today.plusDays(330)
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DatesDialog(start: LocalDate, end: LocalDate, onClose: () -> Unit, onPick: (LocalDate, LocalDate) -> Unit) {
    val state = rememberSaveable(saver = listSaver({ listOf(it.selectedStartDateMillis, it.selectedEndDateMillis) }, { calendar(it[0], it[1]) })) { calendar(millis(start), millis(end)) }
    DatePickerDialog(
        onDismissRequest = onClose,
        confirmButton = {
            val first = state.selectedStartDateMillis
            TextButton(onClick = { first?.let { onPick(day(it), day(state.selectedEndDateMillis ?: it)) } }, enabled = first != null) { Text("Set dates") }
        },
        dismissButton = { TextButton(onClose) { Text("Cancel") } },
    ) {
        DateRangePicker(
            state, Modifier.weight(1f), showModeToggle = false,
            title = { Text("Leave and arrive between", Modifier.padding(start = 24.dp, top = 20.dp), style = MaterialTheme.typography.labelLarge) },
            headline = {
                val (first, last) = state.selectedStartDateMillis to state.selectedEndDateMillis
                Text(
                    if (first == null) "Choose the first day" else "${day(first).short()} – ${last?.let { day(it).short() }.orEmpty()}",
                    Modifier.padding(start = 24.dp, end = 12.dp, bottom = 12.dp), style = MaterialTheme.typography.titleLarge, // in line with the title
                )
            },
            colors = DatePickerDefaults.colors(
                dayInSelectionRangeContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                dayInSelectionRangeContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ),
        )
    }
}
