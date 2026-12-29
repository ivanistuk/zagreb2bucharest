package layover.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.launch
import layover.Leg
import layover.Mode
import layover.Options
import layover.Segment
import layover.Trip
import layover.WizzClub

@Composable
fun TripScreen(model: LayoverViewModel, open: OpenTrip, route: String) {
    val trip = open.trip
    val club = model.settings.wizzClub
    val saved = model.savedAs(open)
    val others = othersOf(model, open)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val context = LocalContext.current
    val messages = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val chapters = remember(trip) { trip.chapters().map { it to trip.moodOf(it) } }
    val scroll = rememberScrollState()
    val horizon = rememberHorizon(scroll, chapters.first().second)
    Scaffold(snackbarHost = { SnackbarHost(messages) }, topBar = { SkyBar(horizon) {
        BackBar(trip.depart.day(), model::back, Color.Transparent) {
            IconButton(onClick = {
                model.toggleSaved()
                messages.currentSnackbarData?.dismiss()
                if (saved == null) scope.launch { messages.showSnackbar("Saved at the top of the first screen. Its price is checked again when you open the app.") }
            }) {
                Icon(
                    painterResource(if (saved != null) R.drawable.ic_bookmark else R.drawable.ic_bookmark_border),
                    contentDescription = if (saved != null) "Remove from saved trips" else "Save this trip",
                )
            }
            IconButton(onClick = { context.share("$route, ${trip.depart.day()}", trip.shareText(route, club, open.checked)) }) {
                Icon(painterResource(R.drawable.ic_share), contentDescription = "Share this trip")
            }
        }
    } }) { insets ->
        val direction = LocalLayoutDirection.current
        val page = Modifier.padding(start = insets.calculateStartPadding(direction), end = insets.calculateEndPadding(direction), top = insets.calculateTopPadding())
        Column(page.fillMaxSize().verticalScroll(scroll).padding(bottom = insets.calculateBottomPadding())) {
            MoodTheme(chapters.first().second) {
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Head(trip, open, route, club)
                    val news = listOfNotNull(open.from?.missing?.let { "${it.missingText()}. The price is from before." }, (saved ?: open.from)?.difference(trip, club))
                    news.forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.tertiary) }
                    if (saved != null && !saved.hasLeft(Instant.now())) WatchSwitch(saved.watched, messages, model::watch)
                    trip.tightText()?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.tertiary) }
                }
            }
            Journey(trip, chapters, horizon, club)
            Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                trip.ticketsText()?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = muted) }
                Text(trip.priceNote(open.checked), style = MaterialTheme.typography.bodyMedium, color = muted)
                if (others.isNotEmpty()) Others(trip, others, club) { model.open(it, open.checked) }
                if (trip.byTrain || others.any { it.byTrain }) TrainCredit()
            }
        }
    }
}

/** The sky of the ride or flight of a [chapter]. */
private fun Trip.moodOf(chapter: Chapter): Mood {
    if (chapter.before != null) return Mood.NIGHT
    val ride = (chapter.first..chapter.last).map(legs::get).let { all -> all.find { it.mode != Mode.TRANSFER } ?: all.first() }
    val flight = ride.segments.getOrNull(chapter.flight).takeIf { ride.mode == Mode.FLIGHT }
    return mood(flight?.depart ?: ride.depart, flight?.arrive ?: ride.arrive)
}

/** What the trip costs and how long it takes. */
@Composable
private fun Head(trip: Trip, open: OpenTrip, route: String, club: Boolean) {
    Column {
        if (open.from != null) Text(route, style = MaterialTheme.typography.titleMedium)
        Text(trip.priceText(club), style = MaterialTheme.typography.displaySmall)
        Text("${trip.people()}, ${trip.timeText()}", style = MaterialTheme.typography.titleMedium)
        if (trip.nights > 0) Text("${trip.nightsText()}, lodging not included", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Turns the messages about a saved trip on and off. Android may have to ask first whether they're allowed. */
@Composable
private fun WatchSwitch(watched: Boolean, notes: SnackbarHostState, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val allowed = messagesAllowed()
    // Goes on as soon as they're allowed, also after a visit to Android's settings.
    var wanted by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(wanted, allowed) {
        if (wanted && allowed) {
            wanted = false
            onChange(true)
        }
    }
    fun refused() {
        scope.launch {
            notes.currentSnackbarData?.dismiss()
            if (notes.showSnackbar("Android doesn't let this app show notifications.", "Settings", duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) {
                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }
        }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (!it) refused() }
    Panel {
        SwitchRow(
            "Tell me when the price changes",
            "Checked about once a day. You get a message if it goes up or down by €$WORTH_TELLING or more, or if something isn't for sale any more.",
            watched && allowed,
        ) { on ->
            wanted = on && !allowed
            when {
                !wanted -> onChange(on)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> ask.launch(Manifest.permission.POST_NOTIFICATIONS)
                else -> refused()
            }
        }
    }
}

/** Whether Android lets the app show messages. You can change that in its settings at any time. */
@Composable
fun messagesAllowed(): Boolean {
    val messages = LocalContext.current.let { remember(it) { Messages(it) } }
    var allowed by remember { mutableStateOf(messages.allowed) }
    LifecycleResumeEffect(messages) {
        allowed = messages.allowed
        onPauseOrDispose {}
    }
    return allowed
}

/** The trips with the same flight but other buses or trains. A tight trip has none, because its flight may be booked in another way. */
@Composable
private fun othersOf(model: LayoverViewModel, open: OpenTrip): List<Trip> {
    val found = model.search as? Search.Done
    val (closer, period, settings) = Triple(model.closer, model.period, model.settings)
    val options = remember(found, closer, period, settings.wizzClub, settings.hourValue) {
        found?.let { Options(it.with(closer, period).result.trips, settings.hourValue.toDouble(), settings.wizzClub) }
    }
    return if (options == null || open.trip.squeezes.isNotEmpty()) emptyList() else options.besides(open.trip)
}

@Composable
private fun Others(trip: Trip, others: List<Trip>, club: Boolean, onOpen: (Trip) -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column {
            Text(trip.othersTitle(others), style = MaterialTheme.typography.titleMedium)
            Text("With the price and travel time of the whole trip", style = MaterialTheme.typography.bodySmall, color = muted)
        }
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
            others.forEachIndexed { i, other ->
                if (i > 0) HorizontalDivider(Modifier.padding(start = 16.dp))
                Row(
                    Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpen(other) }.padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for ((times, stop) in other.rideTexts()) Column {
                            Text(times, style = MaterialTheme.typography.bodyLarge)
                            Text(stop, style = MaterialTheme.typography.bodySmall, color = muted)
                        }
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(other.priceText(club), style = MaterialTheme.typography.titleMedium)
                        Text(other.travelTime.short(), style = MaterialTheme.typography.bodySmall, color = muted)
                    }
                }
            }
        }
    }
}

private fun Context.share(title: String, text: String) {
    val message = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, title).putExtra(Intent.EXTRA_TEXT, text)
    startActivity(Intent.createChooser(message, null))
}

/** The whole trip from door to door: a scene for each ride, flight and night, under the sky of that hour. */
@Composable
private fun Journey(trip: Trip, chapters: List<Pair<Chapter, Mood>>, horizon: Horizon, club: Boolean) {
    // Every day is named once, where it begins.
    val stops = trip.legs.flatMap { leg -> if (leg.mode == Mode.TRANSFER) emptyList() else leg.hops().flatMap { listOf(it.first, it.second) } }
    val (first, last) = trip.legs.first() to trip.legs.last()
    val start = Stop(first.depart, first.from).takeIf { first.mode == Mode.TRANSFER }
    val end = Stop(last.arrive, last.to).takeIf { last.mode == Mode.TRANSFER }
    val all = listOfNotNull(start) + stops + listOfNotNull(end)
    val days = all.filterIndexed { i, stop -> i == 0 || stop.time.toLocalDate() != all[i - 1].time.toLocalDate() }.toSet()
    chapters.forEachIndexed { number, (chapter, mood) ->
        if (chapter.before != null) {
            Night(trip, chapter.before, mood, Modifier.scene(horizon, number, mood, View.CITY))
            return@forEachIndexed
        }
        val legs = (chapter.first..chapter.last).map { it to trip.legs[it] }
        val view = when (legs.find { it.second.mode != Mode.TRANSFER }?.second?.mode) {
            Mode.BUS -> View.BUS
            Mode.TRAIN -> View.TRAIN
            else -> View.FLIGHT
        }
        Scene(mood, view, Modifier.scene(horizon, number, mood, view)) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val muted = MaterialTheme.colorScheme.onSurfaceVariant
                @Composable
                fun note(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = muted)
                if (chapter.first == 0 && chapter.flight == 0) start?.let { Place(it, it in days, big = true) }
                for ((i, leg) in legs) {
                    val goesOn = i == chapter.first && chapter.flight > 0
                    if (i > 0 && !goesOn && trip.nightsBefore(i) == null) trip.pauseBefore(i)?.let { note(it) }
                    if (leg.mode == Mode.TRANSFER) {
                        Transfer(leg, timed = i > 0 && trip.legs[i - 1].mode != Mode.FLIGHT)
                        continue
                    }
                    val hops = leg.hops()
                    // Every flight has its own scene, but a bus or train goes on in the same one after a change.
                    for (j in if (leg.mode == Mode.FLIGHT) chapter.flight..chapter.flight else hops.indices) {
                        val (from, to) = hops[j]
                        Place(from, from in days, big = j == 0 || goesOn)
                        // Everything about the ticket is next to its first ride or flight.
                        if (j == 0) Ticket(leg, trip.adults, club) else Ride(leg.mode, leg.segments[j])
                        Place(to, to in days, big = i == trip.legs.lastIndex && j == hops.lastIndex)
                        if (j < hops.lastIndex) note("Change here: ${Duration.between(to.time, hops[j + 1].first.time).short()}")
                    }
                }
                if (chapter.last == trip.legs.lastIndex) end?.let { Place(it, it in days, big = true) }
            }
        }
    }
}

/** A stay in a city before leg [i], with a button to look for a bed. */
@Composable
private fun Night(trip: Trip, i: Int, mood: Mood, modifier: Modifier) {
    val stay = trip.nightsBefore(i) ?: return
    val links = LocalUriHandler.current
    Scene(mood, View.CITY, modifier, stay.city) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 10.dp)) {
            Text(if (stay.nights == 1) "Night in ${stay.city}" else "${nights(stay.nights)} in ${stay.city}", style = MaterialTheme.typography.headlineMedium)
            Text(
                "${Duration.between(trip.legs[i - 1].arrive, trip.legs[i].depart).short()} here, until ${trip.legs[i].depart.dayAndTime()}",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            trip.lodging(i)?.let { lodging ->
                FilledTonalButton(onClick = { lodging.open(links::openUri) }, Modifier.padding(top = 8.dp), contentPadding = PaddingValues(horizontal = 18.dp)) { Text("Open ${lodging.site}") }
            }
        }
    }
}

/** The way to or from an airport, with when to leave if it's [timed]. */
@Composable
private fun Transfer(leg: Leg, timed: Boolean) {
    val icon = if (leg.byTaxi) R.drawable.ic_taxi else if (leg.fare > 0) R.drawable.ic_bus else R.drawable.ic_walk
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(painterResource(icon), contentDescription = null, Modifier.padding(top = 1.dp).size(20.dp))
        Text(buildAnnotatedString {
            if (timed) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("${leg.depart.time()} ") }
            append(leg.transferText())
        }, style = MaterialTheme.typography.bodyMedium)
    }
}

private val Mode.icon get() = when (this) {
    Mode.TRAIN -> R.drawable.ic_train
    Mode.FLIGHT -> R.drawable.ic_flight
    else -> R.drawable.ic_bus
}

/** A ride or flight after a change, on a ticket that was already shown. */
@Composable
private fun Ride(mode: Mode, ride: Segment) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(painterResource(mode.icon), contentDescription = null, Modifier.padding(top = 1.dp).size(20.dp))
        Column {
            ride.title(mode).takeIf { it.isNotEmpty() }?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
            Text(Duration.between(ride.depart, ride.arrive).short(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** What you ride, what it costs and where to buy it. */
@Composable
private fun Ticket(leg: Leg, adults: Int, club: Boolean) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val care = MaterialTheme.colorScheme.tertiary
    val links = LocalUriHandler.current
    val flight = leg.mode == Mode.FLIGHT
    val discount = if (club) WizzClub.discount(leg, adults) else 0.0
    val name = when (leg.mode) {
        Mode.TRAIN -> "Train"
        Mode.FLIGHT -> "Flight"
        else -> "Bus"
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Column {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(painterResource(leg.mode.icon), name, Modifier.padding(top = 1.dp).size(20.dp))
                Text(leg.title(), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text(leg.priceText(club, adults), style = MaterialTheme.typography.titleMedium)
            }
            val facts = listOfNotNull(
                leg.duration.short(),
                leg.changesText().takeIf { leg.changes > 0 && !flight },
                (if (adults == 1) "cabin bag included" else "cabin bag included for each").takeIf { leg.cabinBag },
                "${euros(discount)} club discount taken off".takeIf { discount > 0 },
            )
            Text(facts.joinToString(", "), Modifier.padding(start = 30.dp), style = MaterialTheme.typography.bodyMedium, color = muted)
        }
        leg.ticketPrices(club, adults)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (leg.mode == Mode.TRAIN) Text(
            listOf(leg.carrier.takeIf { leg.url.isEmpty() }.orEmpty(), leg.trainPriceText()).filter { it.isNotEmpty() }.joinToString(". "),
            style = MaterialTheme.typography.bodySmall, color = care,
        )
        leg.discountNote(club, adults)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = care) }
        leg.warnings().forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = care) }
        leg.togetherText()?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (link in leg.links(adults)) {
                val padding = PaddingValues(horizontal = 18.dp)
                if (link.best) FilledTonalButton(onClick = { link.open(links::openUri) }, contentPadding = padding) { Text("Open ${link.site}") }
                else OutlinedButton(onClick = { link.open(links::openUri) }, contentPadding = padding) { Text("Open ${link.site}") }
            }
        }
    }
}

/** When you are where, and the day where that begins. */
@Composable
private fun Place(stop: Stop, newDay: Boolean, big: Boolean) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("${stop.time.time()} ${stop.place}", Modifier.alignByBaseline(), style = if (big) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge)
        if (newDay) Text(stop.time.day(), Modifier.alignByBaseline(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Transitous asks for a visible link to its sources. */
@Composable
fun TrainCredit() {
    val links = LocalUriHandler.current
    TextButton(onClick = { links.openUri("https://transitous.org/sources/") }, shape = RectangleShape, contentPadding = PaddingValues(0.dp)) {
        Text("Train times from Transitous, with data from OpenStreetMap and others", style = MaterialTheme.typography.bodySmall)
    }
}
