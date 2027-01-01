package layover.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.RangeSliderState
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.time.Duration
import kotlin.math.roundToInt
import layover.Mode
import layover.Trip

/** A line, or dots where there is nothing yet. */
data class Track(val color: Color, val dotted: Boolean = false)

private val LINE = 5.dp
private val DOT = 3.dp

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

/** One end of a dotted line that goes on in the row below or above. */
fun Modifier.routeEnd(start: Boolean, color: Color, dots: Color, inside: Color): Modifier = drawBehind {
    val across = 28.dp.toPx().let { if (layoutDirection == LayoutDirection.Rtl) size.width - it else it }
    val middle = Offset(across, size.height / 2)
    if (start) track(Track(dots, dotted = true), middle, Offset(across, size.height)) else track(Track(dots, dotted = true), middle, Offset(across, 0f))
    stop(color, middle, inside)
}

/** A trip under the sky of its hours, with when it starts and ends and [beside] that whatever counts most. */
@Composable
fun TripHead(trip: Trip, beside: @Composable ColumnScope.() -> Unit) {
    SkyStrip(trip)
    // With large letters, the price goes below the times.
    FlowRow(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Column(Modifier.clearAndSetSemantics { contentDescription = "${trip.depart.dayAndTime()}$NBSP– ${trip.arrivalLabel()}" }) {
            Text("${trip.depart.time()}$NBSP–$NBSP${trip.arrive.time()}", style = MaterialTheme.typography.headlineSmall)
            Text(trip.days(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.End, content = beside)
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
            val time = Duration.between(s.depart, s.arrive)
            if (s.vehicle == Mode.TRANSFER) pause(time) else all += Part(s.vehicle ?: leg.mode, time)
        } else all += Part(leg.look, leg.duration)
        last = leg.arrive
    }
    return all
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
    val dots = Track(MaterialTheme.colorScheme.outline, dotted = true)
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
