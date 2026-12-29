package layover.app

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.RangeSliderState
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.time.Duration
import kotlin.math.roundToInt
import layover.Mode
import layover.Trip

/** A stretch of the journey: a line in the colour of what you ride, or dots while you wait or get to and from an airport. */
data class Track(val color: Color, val dotted: Boolean = false)

private val LINE = 5.dp
private val DOT = 3.dp
private val RAIL = 36.dp
private val PAD = 8.dp

/** The dots are spread evenly with half a gap at both ends, so that they go on evenly in the next part, too. */
private fun DrawScope.track(track: Track, from: Offset, to: Offset) {
    if (!track.dotted) return drawLine(track.color, from, to, LINE.toPx())
    val way = to - from
    val count = (way.getDistance() / 7.dp.toPx()).roundToInt()
    for (i in 0 until count) drawCircle(track.color, DOT.toPx() / 2, from + way * ((i + 0.5f) / count))
}

/** A place where the journey starts, stops or ends. */
private fun DrawScope.stop(color: Color, at: Offset, inside: Color) {
    drawCircle(inside, 6.dp.toPx(), at)
    drawCircle(color, 6.dp.toPx(), at, style = Stroke(3.5.dp.toPx()))
}

/**
 * One step of a trip: the [time], the line with a [stop] or an [icon] on it, and what happens there.
 * The rows touch each other, so that the line runs through the whole trip. [before] and [after] are its parts above and below the stop.
 */
@Composable
fun JourneyRow(
    before: Track?, after: Track?, time: String? = null, stop: Color? = null,
    @DrawableRes icon: Int? = null, iconText: String? = null, tint: Color = Color.Unspecified,
    content: @Composable ColumnScope.() -> Unit,
) {
    // As wide as the times get, also with the largest letters.
    val text = rememberTextMeasurer().measure("00:00", timeStyle()).size
    val (times, line) = with(LocalDensity.current) { text.width.toDp() + 4.dp to text.height.toDp() }
    val ground = MaterialTheme.colorScheme.background
    Row(Modifier.fillMaxWidth().drawBehind {
        val across = (times + RAIL / 2).toPx().let { if (layoutDirection == LayoutDirection.Rtl) size.width - it else it }
        val middle = Offset(across, (PAD + line / 2).toPx())
        before?.let { track(it, Offset(across, 0f), middle) }
        after?.let { track(it, middle, Offset(across, size.height)) }
        stop?.let { stop(it, middle, ground) }
    }) {
        Text(time.orEmpty(), Modifier.width(times).padding(vertical = PAD), style = timeStyle(), softWrap = false)
        Box(Modifier.width(RAIL).padding(top = PAD).height(line), contentAlignment = Alignment.Center) {
            if (icon != null) Icon(painterResource(icon), iconText, Modifier.background(ground, CircleShape).padding(3.dp).size(22.dp), tint = tint)
        }
        Column(Modifier.weight(1f).padding(vertical = PAD), content = content)
    }
}

/** One end of a dotted line that goes on in the row below or above. */
fun Modifier.routeEnd(start: Boolean, color: Color, dots: Color, inside: Color): Modifier = drawBehind {
    val across = 28.dp.toPx().let { if (layoutDirection == LayoutDirection.Rtl) size.width - it else it }
    val middle = Offset(across, size.height / 2)
    if (start) track(Track(dots, dotted = true), middle, Offset(across, size.height)) else track(Track(dots, dotted = true), middle, Offset(across, 0f))
    stop(color, middle, inside)
}

/** The trip drawn to scale: a line for each ride and flight, dots in between, and a moon for a night on the way. */
@Composable
fun RouteBar(trip: Trip, modifier: Modifier = Modifier) {
    val colors = LocalRouteColors.current
    val moon = painterResource(R.drawable.ic_moon)
    val moonColor = MaterialTheme.colorScheme.onSurfaceVariant
    val parts = remember(trip) { trip.parts() }
    Canvas(modifier.height(14.dp).clearAndSetSemantics {}) {
        // A stay of a night or more would squeeze the travel out of view.
        val lengths = parts.map { minOf(it.time.toMinutes(), 600).toFloat() }
        val scale = size.width / lengths.sum().coerceAtLeast(1f)
        val y = size.height / 2
        val round = LINE.toPx() * 0.7f
        fun flip(x: Float) = if (layoutDirection == LayoutDirection.Rtl) size.width - x else x
        var x = 0f
        val starts = lengths.map { length -> x.also { x += length * scale } }
        parts.forEachIndexed { i, part ->
            if (part.mode != null) return@forEachIndexed
            val (from, to) = starts[i] to starts[i] + lengths[i] * scale
            val track = Track(colors.pause, dotted = true)
            if (part.night) {
                val (half, middle) = 7.dp.toPx() to (from + to) / 2
                if (middle - from > 2 * half) track(track, Offset(flip(from), y), Offset(flip(middle - 1.6f * half), y))
                if (to - middle > 2 * half) track(track, Offset(flip(middle + 1.6f * half), y), Offset(flip(to), y))
                translate(flip(middle) - half, y - half) { with(moon) { draw(Size(2 * half, 2 * half), colorFilter = ColorFilter.tint(moonColor)) } }
            } else track(track, Offset(flip(from), y), Offset(flip(to), y))
        }
        // Over the dots, and never too short to see.
        parts.forEachIndexed { i, part ->
            val color = colors.of(part.mode ?: return@forEachIndexed)
            val from = starts[i] + round
            drawLine(color, Offset(flip(from), y), Offset(flip(maxOf(from + 1, starts[i] + lengths[i] * scale - round)), y), 2 * round, StrokeCap.Round)
        }
    }
}

/** The trip drawn between when it starts and when it ends, with the days below. */
@Composable
fun Times(trip: Trip) {
    val whole = "${trip.depart.dayAndTime()}$NBSP– ${trip.arrivalLabel()}"
    // Large letters would leave no room for the line between them.
    if (LocalDensity.current.fontScale >= 1.3f) {
        RouteBar(trip, Modifier.fillMaxWidth())
        Text(whole, style = MaterialTheme.typography.bodyLarge)
        return
    }
    Column(Modifier.clearAndSetSemantics { contentDescription = whole }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(trip.depart.time(), style = timeStyle())
            RouteBar(trip, Modifier.weight(1f))
            Text(trip.arrive.time(), style = timeStyle())
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val muted = MaterialTheme.colorScheme.onSurfaceVariant
            Text(trip.depart.day(), style = MaterialTheme.typography.bodyMedium, color = muted)
            if (trip.arrive.toLocalDate() != trip.depart.toLocalDate()) Text(trip.arrive.day(), style = MaterialTheme.typography.bodyMedium, color = muted)
        }
    }
}

/** A ride or flight, or the time in between, which also holds the ways to and from airports. */
internal data class Part(val mode: Mode?, val time: Duration, val night: Boolean = false)

internal fun Trip.parts(): List<Part> {
    val all = mutableListOf<Part>()
    fun pause(time: Duration, night: Boolean = false) {
        val last = all.lastOrNull()
        if (last != null && last.mode == null) all[all.lastIndex] = Part(null, last.time + time, last.night || night)
        else if (time > Duration.ZERO) all += Part(null, time, night)
    }
    var last = depart
    legs.forEachIndexed { i, leg ->
        pause(Duration.between(last, leg.depart), nightsBefore(i) != null)
        if (leg.mode == Mode.TRANSFER) pause(leg.duration)
        else if (leg.segments.size > 1) leg.segments.forEachIndexed { j, s ->
            if (j > 0) pause(Duration.between(leg.segments[j - 1].arrive, s.depart))
            all += Part(leg.mode, Duration.between(s.depart, s.arrive))
        } else all += Part(leg.mode, leg.duration)
        last = leg.arrive
    }
    return all
}

/** The route of the icon, drawn again and again during a search: a bus to another city, then a flight. */
@Composable
fun RouteLoading() {
    val colors = LocalRouteColors.current
    val ground = MaterialTheme.colorScheme.background
    val time by rememberInfiniteTransition(label = "route").animateFloat(0f, 1f, infiniteRepeatable(tween(2600, easing = LinearEasing)), label = "route")
    Canvas(Modifier.size(200.dp, 72.dp).clearAndSetSemantics {}) {
        val (start, change, end) = listOf(Offset(10.dp.toPx(), size.height - 14.dp.toPx()), Offset(size.width * .48f, size.height - 14.dp.toPx()), Offset(size.width - 10.dp.toPx(), 12.dp.toPx()))
        track(Track(colors.pause, dotted = true), start, change)
        track(Track(colors.pause, dotted = true), change, end)
        // Rides for the first part of the time, flies for the second, and rests at the end.
        val ride = (time / .4f).coerceIn(0f, 1f)
        val flight = ((time - .45f) / .35f).coerceIn(0f, 1f)
        val fade = 1 - ((time - .9f) / .1f).coerceIn(0f, 1f)
        fun between(a: Offset, b: Offset, part: Float) = a + (b - a) * part
        if (ride > 0) drawLine(colors.bus.copy(alpha = fade), start, between(start, change, ride), LINE.toPx(), StrokeCap.Round)
        if (flight > 0) drawLine(colors.flight.copy(alpha = fade), change, between(change, end, flight), LINE.toPx(), StrokeCap.Round)
        stop(colors.bus, start, ground)
        stop(lerp(colors.pause, colors.bus, if (ride == 1f) fade else 0f), change, ground)
        stop(lerp(colors.pause, colors.flight, if (flight == 1f) fade else 0f), end, ground)
    }
}

/** Like the route: a line up to a ring, and dots for the rest. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RouteSlider(value: Float, onChange: (Float) -> Unit, range: ClosedFloatingPointRange<Float>, steps: Int, description: String) {
    val state = remember(range, steps) { SliderState(value, steps, range) }
    state.value = value
    Slider(
        state, onChange, Modifier.semantics { contentDescription = description },
        thumb = { Ring() }, track = { SliderLine(0f, it.coercedValueAsFraction, ringAtStart = false) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RouteRangeSlider(low: Float, high: Float, onChange: (Float, Float) -> Unit, range: ClosedFloatingPointRange<Float>, steps: Int, description: String) {
    val state = remember(range, steps) { RangeSliderState(low, high, steps, range) }
    state.startValue = low
    state.endValue = high
    fun part(value: Float) = (value - range.start) / (range.endInclusive - range.start)
    RangeSlider(
        state, { onChange(it.start, it.endInclusive) }, Modifier.semantics { contentDescription = description },
        startThumb = { Ring() }, endThumb = { Ring() }, track = { SliderLine(part(it.startValue), part(it.endValue), ringAtStart = true) },
    )
}

private val RING = 24.dp

@Composable
private fun Ring() {
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(RING)) { drawCircle(color, size.minDimension / 2 - 2.5.dp.toPx(), style = Stroke(5.dp.toPx())) }
}

/** Ends at the rings, as they're see-through, and otherwise goes as far as they do. */
@Composable
private fun SliderLine(from: Float, to: Float, ringAtStart: Boolean) {
    val color = MaterialTheme.colorScheme.primary
    val dots = Track(LocalRouteColors.current.pause, dotted = true)
    Canvas(Modifier.fillMaxWidth().height(RING)) {
        fun at(x: Float) = Offset(if (layoutDirection == LayoutDirection.Rtl) size.width - x else x, size.height / 2)
        val ring = RING.toPx() / 2
        val (start, end) = from * size.width to to * size.width
        val first = if (ringAtStart) start + ring else -ring
        if (ringAtStart && start > 0) track(dots, at(-ring), at(start - ring))
        if (end - ring > first) track(Track(color), at(first), at(end - ring))
        if (end < size.width) track(dots, at(end + ring), at(size.width + ring))
    }
}

/** With digits of equal width, so that times line up. */
@Composable
fun timeStyle(): TextStyle = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum")
