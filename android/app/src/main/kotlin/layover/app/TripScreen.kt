package layover.app

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.Duration
import java.time.ZonedDateTime
import layover.Leg
import layover.Mode
import layover.Trip
import layover.WizzClub
import layover.price

@Composable
fun TripScreen(trip: Trip, club: Boolean, onBack: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Scaffold(topBar = { BackBar(trip.depart.day(), onBack) }) { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column {
                Text(trip.priceText(club), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold)
                val people = if (trip.adults == 1) "1 adult" else "${trip.adults} adults"
                Text("$people, ${trip.travelTime.short()} " + if (trip.nights > 0) "travelling" else "door to door", style = MaterialTheme.typography.titleMedium)
                if (trip.nights > 0) Text("${trip.nightsText()}, lodging not included", color = muted)
            }
            trip.legs.forEachIndexed { i, leg ->
                if (i > 0) trip.pauseBefore(i)?.let { Text(it, Modifier.padding(start = 16.dp), style = MaterialTheme.typography.bodyMedium, color = muted) }
                if (leg.mode == Mode.TRANSFER) TransferRow(leg) else LegCard(leg, trip.adults, club)
            }
            trip.ticketsText()?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = muted) }
            Text(trip.priceNote(), style = MaterialTheme.typography.bodyMedium, color = muted)
            if (trip.byTrain) TrainCredit()
        }
    }
}

@Composable
private fun TransferRow(leg: Leg) {
    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(painterResource(if (leg.byTaxi) R.drawable.ic_taxi else if (leg.fare > 0) R.drawable.ic_bus else R.drawable.ic_walk), contentDescription = null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(leg.transferText(), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun LegCard(leg: Leg, adults: Int, club: Boolean) {
    val colors = LocalRouteColors.current
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val links = LocalUriHandler.current
    val flight = leg.mode == Mode.FLIGHT
    val train = leg.mode == Mode.TRAIN
    val discount = if (club) WizzClub.discount(leg, adults) else 0.0
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val (icon, name) = when (leg.mode) {
                    Mode.TRAIN -> R.drawable.ic_train to "Train"
                    Mode.FLIGHT -> R.drawable.ic_flight to "Flight"
                    else -> R.drawable.ic_bus to "Bus"
                }
                Icon(painterResource(icon), contentDescription = name, tint = colors.of(leg.mode))
                val title = if (train) leg.number.ifEmpty { "Train" } else listOf(leg.carrier, leg.number).filter { it.isNotEmpty() }.joinToString(" ")
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text(if (train && leg.tariff == null) "about ${euros(leg.fare)}" else "€%.2f".format(leg.price(adults, club)), style = MaterialTheme.typography.titleMedium)
            }
            if (leg.segments.isEmpty()) {
                Stop(leg.depart, leg.from)
                Stop(leg.arrive, leg.to)
            }
            leg.segments.forEachIndexed { i, s ->
                if (i > 0) Text("Change here: ${Duration.between(leg.segments[i - 1].arrive, s.depart).short()}", style = MaterialTheme.typography.bodyMedium, color = muted)
                Stop(s.depart, if (flight) "${airportName(s.from, s.fromCity)} (${s.from})" else s.fromCity)
                Stop(s.arrive, if (flight) "${airportName(s.to, s.toCity)} (${s.to})" else s.toCity)
            }
            val facts = listOfNotNull(
                leg.duration.short(),
                leg.changesText().takeIf { leg.changes > 0 && !flight },
                (if (adults == 1) "cabin bag included" else "cabin bag included for each").takeIf { leg.cabinBag },
                "${euros(discount)} club discount taken off".takeIf { discount > 0 },
            )
            Text(facts.joinToString(", "), style = MaterialTheme.typography.bodyMedium, color = muted)
            leg.ticketPrices(club, adults)?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            if (train) Text(
                listOf(leg.carrier.takeIf { leg.url.isEmpty() }.orEmpty(), leg.trainPriceText()).filter { it.isNotEmpty() }.joinToString(". "),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary,
            )
            leg.discountNote(club, adults)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary) }
            leg.warnings().forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary) }
            leg.togetherText()?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = muted) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (ticket in leg.tickets) {
                    val url = if (ticket.isWizz) ticket.wizzUrl(adults) else ticket.url
                    FilledTonalButton(onClick = { links.openUri(url) }) { Text("Open ${if (ticket.isWizz) "Wizz Air" else ticket.site()} for ${ticket.airports()}") }
                }
                leg.together?.let { OutlinedButton(onClick = { links.openUri(it.url) }) { Text("Open Kiwi for both") } }
                if (leg.isWizz) FilledTonalButton(onClick = { links.openUri(leg.wizzUrl(adults)) }) { Text("Open Wizz Air") }
                if (leg.url.isNotEmpty()) {
                    val site = leg.site()
                    if (leg.isWizz) OutlinedButton(onClick = { links.openUri(leg.url) }) { Text("Open $site") }
                    else FilledTonalButton(onClick = { links.openUri(leg.url) }) { Text("Open $site") }
                }
            }
        }
    }
}

private fun Leg.site(): String = when {
    mode == Mode.TRAIN -> siteName(url)
    mode != Mode.FLIGHT -> "FlixBus"
    "ryanair.com" in url -> "Ryanair"
    else -> "Kiwi"
}

@Composable
private fun Stop(time: ZonedDateTime, place: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(time.time(), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
        Text(place, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Text(time.day(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
