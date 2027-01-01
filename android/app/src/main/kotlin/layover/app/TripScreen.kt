package layover.app

import android.content.Context
import android.content.Intent
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.launch
import layover.Airports
import layover.Leg
import layover.Mode
import layover.Options
import layover.Segment
import layover.SourceException
import layover.Trip
import layover.WizzClub

@Composable
fun TripScreen(model: LayoverViewModel, open: OpenTrip, route: String) {
    var trip by remember(open.trip) { mutableStateOf(model.counted(open.trip)) }
    LaunchedEffect(open.trip) { trip = model.withSeats(open) }
    val club = model.settings.wizzClub
    val saved = model.savedAs(open)
    val others = othersOf(model, open)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val context = LocalContext.current
    val messages = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val now = remember { Instant.now() }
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
        val sides = insets.sides()
        Column(Modifier.padding(top = insets.calculateTopPadding()).fillMaxSize().verticalScroll(scroll).padding(bottom = insets.calculateBottomPadding())) {
            MoodTheme(chapters.first().second) {
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(sides).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Head(trip, open, route, club)
                    val before = saved ?: open.from
                    val news = trip.leftText(now)?.let { listOf(News(it)) } ?: listOfNotNull(
                        open.from?.missing?.let { News("${it.missingText()}. The price is from before.") },
                        before?.let { trip.movesSince(it.first) }?.takeIf { it.isNotEmpty() }?.let { News(it.joinToString(". ", postfix = ".")) },
                        before?.difference(trip, club),
                    )
                    news.forEach { Text(it.text, style = MaterialTheme.typography.bodyMedium, color = it.color) }
                    trip.tightText()?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.tertiary) }
                    open.from?.takeIf { !it.hasLeft(now) }?.let { TripsAround(model, it, messages) }
                }
            }
            Journey(trip, chapters, horizon, sides, club, now)
            Column(Modifier.padding(sides).padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                saved?.history()?.takeIf { it.move(club) }?.let { PriceHistory(it, club) }
                if (saved != null && !saved.hasLeft(now)) WatchSwitch(saved.watched, messages, model::watch)
                if (trip.leftText(now) == null) listOfNotNull(trip.ticketsText(), trip.priceNote(open.checked)).forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = muted) }
                if (others.isNotEmpty()) Others(trip, others, club, model::isSaved) { model.open(it, open.checked) }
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
        PriceText(trip, club, MaterialTheme.typography.displaySmall, MaterialTheme.typography.titleMedium)
        Text("${trip.people()}, ${trip.timeText()}", style = MaterialTheme.typography.titleMedium)
        listOfNotNull(trip.permitText(), "${trip.nightsText()}, lodging not included".takeIf { trip.nights > 0 })
            .forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        // With a long name, both lines are about as long as each other, so that no word is on its own.
        val even = MaterialTheme.typography.bodyMedium.copy(lineBreak = LineBreak.Heading)
        listOfNotNull(trip.shortNightsText()?.let { "$it, counted as travel" }, trip.expectedText()).forEach { Text(it, style = even, color = MaterialTheme.colorScheme.tertiary) }
    }
}

/** Leads from a saved [trip] to the others in its weekend or week. */
@Composable
private fun TripsAround(model: LayoverViewModel, trip: SavedTrip, notes: SnackbarHostState) {
    val scope = rememberCoroutineScope()
    var opening by remember { mutableStateOf(false) }
    OutlinedButton(
        onClick = {
            scope.launch { // ends when you leave this screen
                opening = true
                val problem = try {
                    model.openAround(trip)
                    null
                } catch (e: SourceException) {
                    e.advice()
                }
                opening = false
                if (problem != null) notes.showSnackbar(problem)
            }
        },
        enabled = !opening, colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
    ) { Text("See other trips that ${if (trip.searchAround(model.settings).weekendOnly) "weekend" else "week"}") }
}

/** Turns the messages about a saved trip on and off. */
@Composable
private fun WatchSwitch(watched: Boolean, notes: SnackbarHostState, onChange: (Boolean) -> Unit) {
    val allowed = messagesAllowed()
    Panel {
        SwitchRow(
            "Tell me about changes",
            "Checked daily: €$WORTH_TELLING up or down, few seats left, moved or sold out",
            watched && allowed, messageSwitch(allowed, notes, onChange),
        )
        val held = heldBack()
        if (watched && allowed && held != null) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
            Text(held.text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            TextButton(onClick = held.help, contentPadding = PaddingValues(0.dp)) { Text(held.button) }
        }
    }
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
private fun Others(trip: Trip, others: List<Trip>, club: Boolean, isSaved: (Trip) -> Boolean, onOpen: (Trip) -> Unit) {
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
                        // Those like the trip itself don't need to say it again.
                        other.expectedText()?.takeIf { !trip.expected }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
                        if (isSaved(other)) SavedMark()
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        PriceText(other, club, MaterialTheme.typography.titleMedium)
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
private fun Journey(trip: Trip, chapters: List<Pair<Chapter, Mood>>, horizon: Horizon, sides: PaddingValues, club: Boolean, now: Instant) {
    // Every day is named once, where it begins.
    val stops = trip.legs.flatMap { leg -> if (leg.mode == Mode.TRANSFER) emptyList() else leg.hops().flatMap { listOf(it.first, it.second) } }
    val (first, last) = trip.legs.first() to trip.legs.last()
    val start = Stop(first.depart, first.from).takeIf { first.mode == Mode.TRANSFER }
    val end = Stop(last.arrive, last.to).takeIf { last.mode == Mode.TRANSFER }
    val all = listOfNotNull(start) + stops + listOfNotNull(end)
    val days = all.filterIndexed { i, stop -> i == 0 || stop.time.toLocalDate() != all[i - 1].time.toLocalDate() }.toSet()
    chapters.forEachIndexed { number, (chapter, mood) ->
        if (chapter.before != null) {
            Night(trip, chapter.before, mood, sides, now, Modifier.scene(horizon, number, mood, View.CITY))
            return@forEachIndexed
        }
        val legs = (chapter.first..chapter.last).map { it to trip.legs[it] }
        val view = when (legs.find { it.second.mode != Mode.TRANSFER }?.second?.look) {
            Mode.BUS -> View.BUS
            Mode.TRAIN -> View.TRAIN
            Mode.FERRY -> View.FERRY
            else -> View.FLIGHT
        }
        Scene(mood, view, sides, Modifier.scene(horizon, number, mood, view)) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val muted = MaterialTheme.colorScheme.onSurfaceVariant
                @Composable
                fun note(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = muted)
                if (chapter.first == 0 && chapter.flight == 0) start?.let { Place(it, it in days, big = true) }
                for ((i, leg) in legs) {
                    val goesOn = i == chapter.first && chapter.flight > 0
                    if (i > 0 && !goesOn && trip.nightsBefore(i) == null) trip.pauseBefore(i)?.let { note(it) }
                    if (leg.mode == Mode.TRANSFER) {
                        Transfer(leg, timed = i in 1 until trip.legs.lastIndex && leg.from !in Airports.all)
                        continue
                    }
                    val hops = leg.hops()
                    // Every flight has its own scene, but a bus or train goes on in the same one after a change.
                    for (j in if (leg.mode == Mode.FLIGHT) chapter.flight..chapter.flight else hops.indices) {
                        val (from, to) = hops[j]
                        Place(from, from in days, big = j == 0 || goesOn)
                        when {
                            leg.tickets.isNotEmpty() -> Ticket(leg.tickets[j], trip.adults, club, now)
                            leg.mode == Mode.FLIGHT && hops.size > 1 -> Ride(leg.mode, leg.segments[j], "price for both flights below")
                            // A bus or train with a change is one ticket, which is next to the first ride.
                            j == 0 -> Ticket(leg, trip.adults, club, now)
                            else -> Ride(leg.mode, leg.segments[j])
                        }
                        Place(to, to in days, big = i == trip.legs.lastIndex && j == hops.lastIndex)
                        if (to.time == trip.ukEntry) {
                            note(trip.ukText())
                            if (trip.depart.toInstant() > now) Links(listOf(UK_PERMIT_LINK))
                        }
                        if (j < hops.lastIndex) {
                            note(changeText(to.time, hops[j + 1].first.time))
                            leg.warnings().forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
                        }
                    }
                }
                if (chapter.last == trip.legs.lastIndex) end?.let { Place(it, it in days, big = true) }
                if (chapter.flight > 0) BothFlights(trip.legs[chapter.first], trip.adults, club, now)
            }
        }
    }
}

/** A stay in a city before leg [i], with a button to look for a bed. */
@Composable
private fun Night(trip: Trip, i: Int, mood: Mood, sides: PaddingValues, now: Instant, modifier: Modifier) {
    val stay = trip.nightsBefore(i) ?: return
    val links = LocalUriHandler.current
    Scene(mood, View.CITY, sides, modifier, stay.city) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 10.dp)) {
            Text(if (stay.nights == 1) "Night in ${stay.city}" else "${nights(stay.nights)} in ${stay.city}", style = MaterialTheme.typography.headlineMedium)
            Text(
                "${Duration.between(trip.legs[i - 1].arrive, trip.legs[i].depart).short()} here, until ${trip.legs[i].depart.dayAndTime()}",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            trip.lodging(i)?.takeIf { trip.legs[i].depart.toInstant() > now }?.let { lodging ->
                FilledTonalButton(onClick = { lodging.open(links::openUri) }, Modifier.padding(top = 8.dp), contentPadding = PaddingValues(horizontal = 18.dp)) { Text("Open ${lodging.site}") }
            }
        }
    }
}

/** The way to or from an airport or a station outside of the place, with when to leave if it's [timed]. */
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
    Mode.FERRY -> R.drawable.ic_ferry
    Mode.TRANSFER -> R.drawable.ic_taxi
    else -> R.drawable.ic_bus
}

/** A ride or flight on a ticket that's shown elsewhere. The [note] can say where. */
@Composable
private fun Ride(mode: Mode, ride: Segment, note: String? = null) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(painterResource((ride.vehicle ?: mode).icon), contentDescription = null, Modifier.padding(top = 1.dp).size(20.dp))
        Column {
            ride.title(mode).takeIf { it.isNotEmpty() }?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
            Text(
                listOfNotNull(Duration.between(ride.depart, ride.arrive).short(), note).joinToString(", "),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** What two flights cost in one booking and where to buy it, if that's how they are sold or at least another way to get them. */
@Composable
private fun BothFlights(leg: Leg, adults: Int, club: Boolean, now: Instant) {
    val ahead = leg.depart.toInstant() > now
    val other = leg.together
    if (leg.tickets.isNotEmpty() && (other == null || !ahead)) return
    Box(Modifier.padding(top = 8.dp)) {
        Panel {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(if (other != null) "Or both in one booking" else "Both flights in one booking", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Text(if (other != null) cents(other.fare) else leg.priceText(club, adults), style = MaterialTheme.typography.titleMedium)
                }
                listOfNotNull(leg.togetherText(club, adults), leg.bagText(adults)?.replaceFirstChar { it.uppercase() }).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                leg.seats?.takeIf { ahead }?.let { seats ->
                    SeatsLeft(seats)
                    seats.thenText(adults)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                if (ahead && other == null) leg.compareNote()?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (ahead) Links(if (other != null) listOf(BookingLink("Kiwi", other.url, best = false)) else leg.links(adults))
            }
        }
    }
}

@Composable
private fun Links(links: List<BookingLink>) {
    val uris = LocalUriHandler.current
    val padding = PaddingValues(horizontal = 18.dp)
    val outlined = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (link in links) {
            if (link.best) FilledTonalButton(onClick = { link.open(uris::openUri) }, contentPadding = padding) { Text("Open ${link.site}") }
            else OutlinedButton(onClick = { link.open(uris::openUri) }, colors = outlined, contentPadding = padding) { Text("Open ${link.site}") }
        }
    }
}

/** What you ride, what it costs and, until it leaves, where to buy it. For a train with a change, that's only the first one, but the price is for all. */
@Composable
private fun Ticket(leg: Leg, adults: Int, club: Boolean, now: Instant) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val care = MaterialTheme.colorScheme.tertiary
    val flight = leg.mode == Mode.FLIGHT
    val discount = if (club) WizzClub.discount(leg, adults) else 0.0
    val first = leg.segments.firstOrNull().takeIf { !flight && leg.segments.size > 1 }
    val vehicle = if (first == null) leg.look else first.vehicle ?: leg.mode
    val name = vehicle.word().replaceFirstChar { it.uppercase() }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(Modifier.animateContentSize()) { // the seats take a moment to find out
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(painterResource(vehicle.icon), name, Modifier.padding(top = 1.dp).size(20.dp))
                Text(first?.title(leg.mode)?.ifEmpty { name } ?: leg.title(), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text(leg.priceText(club, adults), style = MaterialTheme.typography.titleMedium)
            }
            val facts = listOfNotNull(
                if (first == null) leg.duration.short() else Duration.between(first.depart, first.arrive).short(),
                leg.changesText().takeIf { leg.changes > 0 && !flight && first == null },
                leg.bagText(adults),
                "${euros(discount)} club discount taken off".takeIf { discount > 0 },
            )
            Text((listOf(facts.joinToString(", ")) + listOfNotNull(first?.let { leg.wholeText() })).joinToString(". "), Modifier.padding(start = 30.dp), style = MaterialTheme.typography.bodyMedium, color = muted)
            leg.seats?.takeIf { leg.depart.toInstant() > now }?.let { seats ->
                SeatsLeft(seats, Modifier.padding(start = 30.dp))
                seats.thenText(adults)?.let { Text(it, Modifier.padding(start = 30.dp), style = MaterialTheme.typography.bodyMedium, color = muted) }
            }
        }
        listOfNotNull(leg.taxiText(), leg.expectedText()).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = care) }
        if (leg.mode == Mode.TRAIN) Text(
            listOf(leg.carrier.takeIf { leg.url.isEmpty() }.orEmpty(), leg.trainPriceText()).filter { it.isNotEmpty() }.joinToString(". "),
            style = MaterialTheme.typography.bodySmall, color = care,
        )
        leg.guessNote()?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
        if (leg.depart.toInstant() > now) {
            leg.compareNote()?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
            Links(leg.links(adults))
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
        Text("Timetables from Transitous, with data from OpenStreetMap and others", style = MaterialTheme.typography.bodySmall)
    }
}
