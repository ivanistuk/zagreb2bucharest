package layover.app

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import layover.Airports
import layover.Mode
import layover.Trip

/** Where the sun stands: its [height] over the horizon in degrees, below 0 at night, and whether it's still [rising]. */
data class Sun(val height: Double, val rising: Boolean)

/** By the usual short formula of the Astronomical Almanac, which is right within a fraction of a degree. */
fun sunAt(time: Instant, lat: Double, lon: Double): Sun {
    fun rad(degrees: Double) = degrees * PI / 180
    val days = time.toEpochMilli() / 86_400_000.0 - 10_957.5 // since noon on 1 January 2000
    val anomaly = rad(357.528 + 0.9856003 * days)
    val along = rad(280.46 + 0.9856474 * days + 1.915 * sin(anomaly) + 0.02 * sin(2 * anomaly))
    val tilt = rad(23.439)
    val ascension = atan2(cos(tilt) * sin(along), cos(along))
    val declination = asin(sin(tilt) * sin(along))
    val hour = rad((18.697374558 + 24.06570982441908 * days).mod(24.0) * 15 + lon) - ascension
    val height = asin(sin(rad(lat)) * sin(declination) + cos(rad(lat)) * cos(declination) * cos(hour))
    return Sun(height * 180 / PI, rising = sin(hour) < 0)
}

/** The sun along the trip. The airports say where that is, which is close enough for the buses to them, too. */
fun Trip.sunAt(time: ZonedDateTime): Sun {
    val known = legs.filter { it.mode == Mode.FLIGHT }.flatMap { listOf(it.depart to it.from, it.arrive to it.to) }.mapNotNull { (at, code) -> Airports[code]?.let { at to it } }
    val next = known.indexOfFirst { it.first >= time }
    if (known.isEmpty()) return sunAt(time.toInstant(), 46.0, time.offset.totalSeconds / 240.0)
    if (next <= 0) return (if (next == 0) known.first() else known.last()).second.let { sunAt(time.toInstant(), it.lat, it.lon) }
    val (before, after) = known[next - 1] to known[next]
    val way = Duration.between(before.first, after.first).toMillis().coerceAtLeast(1)
    val part = Duration.between(before.first, time).toMillis().toDouble() / way
    fun between(a: Double, b: Double) = a + (b - a) * part
    return sunAt(time.toInstant(), between(before.second.lat, after.second.lat), between(before.second.lon, after.second.lon))
}

internal val SUN = Color(0xFFFFE9A8)
private val NIGHT = Color(0xFF1C1D5C)
private val DAY = Color(0xFF79C0F2)
private val MORNING = listOf(-14.0 to NIGHT, -7.0 to Color(0xFF4A3585), -1.0 to Color(0xFFF59C6E), 4.0 to Color(0xFFFBCFA8), 9.0 to Color(0xFFB9DDF6), 15.0 to DAY)
private val EVENING = listOf(-14.0 to NIGHT, -7.0 to Color(0xFF5A3A86), -1.0 to Color(0xFFE5647A), 4.0 to Color(0xFFF7AE8E), 9.0 to Color(0xFFB9DDF6), 13.0 to DAY)

/** The colour of the sky low over the horizon. */
fun Sun.sky(): Color {
    val scale = if (rising) MORNING else EVENING
    val above = scale.indexOfFirst { it.first >= height }
    if (above <= 0) return if (above == 0) scale.first().second else scale.last().second
    val (low, high) = scale[above - 1] to scale[above]
    return lerp(low.second, high.second, ((height - low.first) / (high.first - low.first)).toFloat())
}

/** The colour high up, which the light of the morning and the evening doesn't reach. */
private fun Sun.zenith(): Color = lerp(NIGHT, DAY, ((height + 10) / 22).coerceIn(0.0, 1.0).toFloat())

/** The sky during a ride. The morning and the evening are soon over, so they count if it leaves then, and else the sky half-way. */
internal fun Trip.mood(from: ZonedDateTime, to: ZonedDateTime): Mood =
    sunAt(from).mood().takeIf { it == Mood.MORNING || it == Mood.EVENING } ?: sunAt(from + Duration.between(from, to).dividedBy(2)).mood()

/** What each ride is drawn in. A plane goes over the sky in white. */
internal fun Mode.color() = when (this) {
    Mode.BUS -> Lamp
    Mode.TRAIN -> Color(0xFF8BE8C0)
    Mode.FERRY -> Color(0xFF8CC8FF)
    else -> Color.White
}

/** The land at the lower edge, and where on it buses and trains run. */
internal val LAND = Color(0xFF0F0F33)
private val ROAD = 18.dp

private fun DrawScope.land(scale: Float = 1f) {
    val (w, low) = size.width to size.height
    fun y(up: Float) = low - up.dp.toPx() * scale
    drawPath(Path().apply {
        moveTo(0f, y(16f))
        cubicTo(w * .11f, y(32f), w * .2f, y(14f), w * .31f, y(23f))
        cubicTo(w * .42f, y(32f), w * .53f, y(36f), w * .64f, y(21f))
        cubicTo(w * .75f, y(8f), w * .87f, y(30f), w, y(19f))
        lineTo(w, low)
        lineTo(0f, low)
        close()
    }, LAND)
}

/** None of them stands right beside the [moon]. */
internal fun DrawScope.stars(from: Float, to: Float, low: Float, seed: Int, alpha: Float = 1f, moon: Offset? = null) {
    val random = Random(seed)
    repeat(((to - from) / 9.dp.toPx()).toInt()) {
        val at = Offset(from + random.nextFloat() * (to - from), 6.dp.toPx() + random.nextFloat() * (low - 6.dp.toPx()))
        val radius = (0.7f + random.nextFloat() * 0.7f).dp.toPx()
        if (moon == null || (at - moon).getDistance() > 24.dp.toPx()) drawCircle(Color.White, radius, at, alpha = .9f * alpha)
    }
}

internal fun DrawScope.moon(moon: Painter, at: Offset, radius: Float, alpha: Float = 1f) =
    translate(at.x - radius, at.y - radius) { with(moon) { draw(Size(2 * radius, 2 * radius), alpha, colorFilter = ColorFilter.tint(Color(0xFFFFF3CF))) } }

/** A ride along the ground or a flight over it, up to [part] of the way. */
private fun DrawScope.ride(mode: Mode, from: Float, to: Float, part: Float = 1f, scale: Float = 1f) {
    val y = size.height - ROAD.toPx() * scale
    val color = mode.color()
    val end = if (mode == Mode.FLIGHT) {
        val lift = minOf(76.dp.toPx(), (to - from) * .9f + 22.dp.toPx()) * scale
        val arc = Path().apply { moveTo(from, y); quadraticTo((from + to) / 2, y - lift, to, y) }
        val measure = PathMeasure().apply { setPath(arc, false) }
        val flown = Path().also { measure.getSegment(0f, measure.length * part, it) }
        drawPath(if (part == 1f) arc else flown, color, style = Stroke(3.5.dp.toPx(), cap = StrokeCap.Round))
        measure.getPosition(measure.length * part)
    } else Offset(from + (to - from) * part, y).also { drawLine(color, Offset(from, y), it, 4.5.dp.toPx(), StrokeCap.Round) }
    drawCircle(Color.White, 4.dp.toPx(), Offset(from, y))
    drawCircle(Color.White, 4.dp.toPx(), end)
}

private const val SAMPLES = 60

/** How large the land and the flights are on a strip, which is low so that more trips are in sight. */
private const val SMALL = .75f

/** The whole trip under the sky of its hours, drawn to scale: buses and trains on the ground, flights as arcs, stars at night. */
@Composable
fun SkyStrip(trip: Trip, modifier: Modifier = Modifier) {
    val moon = painterResource(R.drawable.ic_moon)
    val parts = remember(trip) { trip.parts() }
    // A stay of a night or more would squeeze the travel out of view.
    val lengths = remember(parts) { parts.map { minOf(it.time.toMinutes(), 600).toFloat() } }
    val whole = lengths.sum().coerceAtLeast(1f)
    val suns = remember(trip) {
        List(SAMPLES + 1) { i ->
            var rest = whole * i / SAMPLES
            var at = 0
            while (at < parts.lastIndex && rest > lengths[at]) rest -= lengths[at++]
            val within = if (lengths[at] > 0) (rest / lengths[at]).coerceAtMost(1f) else 0f
            val before = parts.take(at).fold(Duration.ZERO) { sum, part -> sum + part.time }
            trip.sunAt(trip.depart + before + Duration.ofSeconds((parts[at].time.seconds * within).toLong()))
        }
    }
    val sky = remember(suns) { suns.mapIndexed { i, sun -> i.toFloat() / SAMPLES to sun.sky() }.toTypedArray() }
    Canvas(modifier.fillMaxWidth().height(80.dp).clearAndSetSemantics {}) {
        scale(if (layoutDirection == LayoutDirection.Rtl) -1f else 1f, 1f) {
            drawRect(Brush.horizontalGradient(*sky))
            // From where to where along the strip it's like that.
            val step = size.width / SAMPLES
            fun stretches(fits: (Sun) -> Boolean): List<Pair<Float, Float>> = suns.indices.filter { fits(suns[it]) }.fold(emptyList<IntRange>()) { all, i ->
                if (all.lastOrNull()?.last == i - 1) all.dropLast(1).plusElement(all.last().first..i) else all.plusElement(i..i)
            }.map { it.first * step to it.last * step }
            val nights = stretches { it.height < -9 }
            fun middle(all: List<Pair<Float, Float>>) = all.maxByOrNull { it.second - it.first }?.takeIf { it.second - it.first > 40.dp.toPx() }?.let { (it.first + it.second) / 2 }
            val light = middle(nights)?.let { Offset(it, 18.dp.toPx()) }
            nights.forEach { (from, to) -> stars(from, to, size.height * .6f, trip.depart.dayOfYear, moon = light) }
            if (light != null) moon(moon, light, 10.dp.toPx())
            middle(stretches { it.height > 6 })?.let { drawCircle(SUN, 10.dp.toPx(), Offset(it, 18.dp.toPx())) }
            land(SMALL)
            var x = 0f
            parts.forEachIndexed { i, part ->
                val (from, to) = x to x + lengths[i] / whole * size.width
                x = to
                // Never too short to see, and never over the edge.
                val (edge, spare) = 7.dp.toPx() to maxOf(0f, 14.dp.toPx() - (to - from)) / 2
                val start = (from - spare).coerceIn(edge, size.width - edge - 14.dp.toPx())
                if (part.mode != null) ride(part.mode, start, (to + spare).coerceIn(start + 14.dp.toPx(), size.width - edge), scale = SMALL)
            }
        }
    }
}

/** A trip again and again during a search, from one evening to the next: a bus, a night, and a flight in the morning. */
@Composable
fun SkyLoading(modifier: Modifier = Modifier) {
    val moon = painterResource(R.drawable.ic_moon)
    val time by rememberInfiniteTransition(label = "sky").animateFloat(0f, 1f, infiniteRepeatable(tween(7000, easing = LinearEasing)), label = "sky")
    Canvas(modifier.fillMaxWidth().height(168.dp).clip(RoundedCornerShape(24.dp)).clearAndSetSemantics {}) {
        // It gets dark at .15 of the time and light again at .5.
        val night = (time - .15f) / .35f
        val day = ((time + .5f) % 1f) / .65f
        val sun = Sun(if (night in 0f..1f) -22 * sin(night * PI) else 24 * sin(day * PI), rising = time in .325f..<.825f)
        drawRect(Brush.verticalGradient(listOf(sun.zenith(), sun.sky()), endY = size.height * .8f))
        val dark = ((-sun.height - 6) / 6).coerceIn(0.0, 1.0).toFloat()
        stars(0f, size.width, size.height * .6f, 3, dark)
        moon(moon, Offset(size.width * night, 40.dp.toPx()), 16.dp.toPx(), dark)
        if (sun.height > -8) drawCircle(SUN, 16.dp.toPx(), Offset(size.width * day, size.height - (30 + sun.height * 4).toFloat().dp.toPx()))
        land()
        ride(Mode.BUS, size.width * .1f, size.width * .4f, (time / .2f).coerceIn(.01f, 1f))
        if (time > .55f) ride(Mode.FLIGHT, size.width * .48f, size.width * .9f, ((time - .55f) / .25f).coerceIn(.01f, 1f))
    }
}
