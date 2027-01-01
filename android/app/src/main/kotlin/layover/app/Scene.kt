package layover.app

import android.app.Activity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import layover.Mode

/**
 * The time of day, with colours in which everything can be read. The writing stands between [top] and [middle],
 * and the sky goes on to [low] behind the picture below it.
 */
enum class Mood(val top: Color, val middle: Color, val low: Color, val far: Color, val near: Color, val dark: Boolean) {
    NIGHT(Color(0xFF191544), Color(0xFF23246B), Color(0xFF2E2F80), Color(0xFF1A1B52), Color(0xFF0E0E30), true),
    MORNING(Color(0xFFFBC4A0), Color(0xFFD9E3EE), Color(0xFF8CCBF5), Color(0xFF7D92CB), Color(0xFF3D4488), false),
    DAY(Color(0xFFA9D8F8), Color(0xFF97D0F7), Color(0xFFD3EDFC), Color(0xFF86A9DB), Color(0xFF45519A), false),
    EVENING(Color(0xFF2B2160), Color(0xFF85386F), Color(0xFFF07F5F), Color(0xFF4A2458), Color(0xFF191544), true),
}

fun Sun.mood(): Mood = when {
    height < -9 || rising && height < -5 -> Mood.NIGHT
    rising && height < 20 -> Mood.MORNING
    !rising && height < 7 -> Mood.EVENING
    else -> Mood.DAY
}

/** Whatever is in here gets colours that suit the sky behind it, or the usual ones where there's no sky. */
@Composable
fun MoodTheme(mood: Mood?, content: @Composable () -> Unit) {
    val plain = MaterialTheme.colorScheme
    val colors = mood?.colors(plain) ?: plain
    MaterialTheme(colors) { CompositionLocalProvider(LocalContentColor provides colors.onBackground, content = content) }
}

private fun Mood.colors(plain: ColorScheme): ColorScheme {
    val ink = if (dark) Color.White else Ink
    val paper = if (dark) Ink else Color.White
    val panel = if (dark) Color(0x24FFFFFF) else Color(0x66FFFFFF)
    return plain.copy(
        primary = ink, onPrimary = paper, secondaryContainer = ink, onSecondaryContainer = paper,
        background = top, onBackground = ink, surface = top, onSurface = ink,
        onSurfaceVariant = if (dark) Color(0xFFE6E0F4) else Color(0xFF34355F), tertiary = if (dark) Color(0xFFFFD2C4) else Color(0xFF87190A),
        surfaceContainerLow = panel, surfaceContainerHighest = panel, outline = ink.copy(alpha = .7f), outlineVariant = ink.copy(alpha = .5f),
    )
}

/** The clock and the battery at the top of the screen in a colour that can be seen on this sky. */
@Composable
private fun StatusBar(mood: Mood?) {
    val window = (LocalView.current.context as? Activity)?.window ?: return
    val usual = !isSystemInDarkTheme()
    if (!LocalIsCurrent.current) return // the next page has its own already
    DisposableEffect(window, mood, usual) {
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.isAppearanceLightStatusBars = mood?.dark?.not() ?: usual
        onDispose { bars.isAppearanceLightStatusBars = usual }
    }
}

/** Knows which scene of a page is right below the bar at the top. What's above the scenes has the [first] sky. */
@Stable
class Horizon(private val scroll: ScrollState, private val first: Mood, private val density: Density) {
    /** From where to where a scene goes without the ground, which looks like what follows, and how high the sky behind its text is. */
    private data class Stretch(val top: Float, val sky: Float, val end: Float, val mood: Mood)

    private val scenes = mutableStateMapOf<Int, Stretch>()
    private val here by derivedStateOf { scenes.values.filter { scroll.value < it.end }.minByOrNull { it.top } }

    /** The sky below the bar, or null after the last scene. */
    val mood by derivedStateOf { if (scenes.isEmpty()) first else here?.mood }

    fun place(i: Int, mood: Mood, view: View, top: Float, height: Int) = with(density) {
        scenes[i] = Stretch(top, height - view.height.toPx(), top + height - view.ground.toPx(), mood)
    }

    /** The colour of the sky at the lower edge of the bar. Writing can be read on it everywhere, so not down to the horizon. */
    fun color(plain: Color): Color = here?.let { lerp(it.mood.top, it.mood.middle, ((scroll.value - it.top) / it.sky).coerceIn(0f, 1f)) } ?: if (scenes.isEmpty()) first.top else plain
}

/** Tells the [horizon] where scene [i] of the page is. */
fun Modifier.scene(horizon: Horizon, i: Int, mood: Mood, view: View): Modifier = onPlaced { horizon.place(i, mood, view, it.positionInParent().y, it.size.height) }

@Composable
fun rememberHorizon(scroll: ScrollState, first: Mood): Horizon {
    val density = LocalDensity.current
    return remember(scroll, first, density) { Horizon(scroll, first, density) }
}

/** What stays at the top while a page with scenes is scrolled. It goes on with the sky right below it. */
@Composable
fun SkyBar(horizon: Horizon, content: @Composable () -> Unit) {
    val plain = MaterialTheme.colorScheme.background
    StatusBar(horizon.mood)
    Box(Modifier.drawBehind { drawRect(horizon.color(plain)) }) { MoodTheme(horizon.mood, content) }
}

/** What's to be seen at the lower edge of a scene, and how high the [ground] in it is. */
enum class View(val height: Dp, val ground: Dp) { BUS(112.dp, 20.dp), TRAIN(112.dp, 20.dp), FERRY(112.dp, 20.dp), FLIGHT(112.dp, 0.dp), CITY(124.dp, 12.dp) }

/** What has to stay free at the left and the right, such as next to the camera when the phone is held sideways. */
@Composable
fun PaddingValues.sides(): PaddingValues = LocalLayoutDirection.current.let { PaddingValues(start = calculateStartPadding(it), end = calculateEndPadding(it)) }

/** A part of the trip: what happens there, with the sky of that hour and a picture below. They go on at the [sides], but the content doesn't. */
@Composable
fun Scene(mood: Mood, view: View, sides: PaddingValues, modifier: Modifier = Modifier, city: String = "", content: @Composable ColumnScope.() -> Unit) {
    val moon = painterResource(R.drawable.ic_moon)
    val plane = painterResource(R.drawable.ic_flight)
    MoodTheme(mood) {
        Column(
            modifier.fillMaxWidth().drawBehind {
                val sky = size.height - view.height.toPx()
                drawRect(Brush.verticalGradient(listOf(mood.top, mood.middle), endY = sky), size = Size(size.width, sky + 1))
                translate(top = sky) { Picture(Size(size.width, view.height.toPx()), this).draw(mood, view, moon, plane, city) }
            }.padding(sides).padding(bottom = view.height),
            content = content,
        )
    }
}

/** Drawn on a ground of 390 by the height of the view, and as wide as the screen is. */
private class Picture(private val area: Size, private val on: DrawScope) {
    private val dp = with(on) { 1.dp.toPx() }
    private val low = area.height

    private fun x(share: Float) = area.width * share
    private fun y(up: Float) = low - up * dp

    fun draw(mood: Mood, view: View, moon: Painter, plane: Painter, city: String) = with(on) {
        drawRect(Brush.verticalGradient(listOf(mood.middle, mood.low), endY = low), size = area)
        val light = Offset(if (view == View.CITY) x(.84f) else x(.14f), 26 * dp)
        if (mood == Mood.NIGHT) {
            stars(0f, area.width, low * .5f, view.ordinal + 5, moon = light)
            moon(moon, light, 17 * dp)
        } else if (!mood.dark) drawCircle(SUN, 17 * dp, light)
        when (view) {
            View.BUS, View.TRAIN, View.FERRY -> {
                hills(mood)
                when (view) {
                    View.BUS -> bus(mood)
                    View.TRAIN -> train(mood)
                    else -> ferry(mood)
                }
            }
            View.FLIGHT -> {
                val ink = if (mood.dark) Color.White else Ink
                val way = Path().apply { moveTo(x(.3f), y(44f)); quadraticTo(x(.7f), y(50f), x(1f), y(98f)) }
                drawPath(way, Color.White, style = Stroke(3.5f * dp, cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(.1f, 9 * dp))))
                val at = Offset(x(.66f), y(54f))
                rotate(68f, at) { translate(at.x - 20 * dp, at.y - 20 * dp) { with(plane) { draw(Size(40 * dp, 40 * dp), colorFilter = ColorFilter.tint(ink)) } } }
                clouds(if (mood == Mood.NIGHT) Color(0xFF45468F) else if (mood.dark) Color(0xFF6D3A6E) else Color.White)
            }
            View.CITY -> skyline(mood, city)
        }
    }

    private fun hills(mood: Mood) = with(on) {
        drawPath(Path().apply {
            moveTo(0f, y(40f)); cubicTo(x(.13f), y(70f), x(.24f), y(52f), x(.36f), y(60f)); cubicTo(x(.5f), y(69f), x(.62f), y(78f), x(.77f), y(58f))
            cubicTo(x(.86f), y(46f), x(.93f), y(62f), x(1f), y(70f)); lineTo(x(1f), low); lineTo(0f, low); close()
        }, mood.far)
        drawPath(Path().apply {
            moveTo(0f, y(20f)); cubicTo(x(.2f), y(38f), x(.38f), y(16f), x(.59f), y(28f)); cubicTo(x(.72f), y(35f), x(.87f), y(32f), x(1f), y(24f))
            lineTo(x(1f), low); lineTo(0f, low); close()
        }, mood.near)
    }

    /** [length] of a wheel-based box with a row of windows. */
    private fun box(left: Float, up: Float, length: Float, color: Color, glass: Color) = with(on) {
        drawRoundRect(color, Offset(left, y(up + 22)), Size(length * dp, 22 * dp), CornerRadius(5 * dp))
        drawRoundRect(glass, Offset(left + 5 * dp, y(up + 17)), Size((length - 10) * dp, 8 * dp), CornerRadius(2 * dp))
    }

    private fun lights(left: Float, up: Float) = with(on) {
        drawPath(Path().apply { moveTo(left, y(up + 9)); lineTo(left + 36 * dp, y(up + 14)); lineTo(left + 36 * dp, y(up)); lineTo(left, y(up + 4)); close() }, SUN, alpha = .55f)
    }

    private fun bus(mood: Mood) = with(on) {
        val left = x(.68f)
        box(left, 28f, 58f, Lamp, Ink)
        for (wheel in listOf(14, 44)) drawCircle(Color(0xFF0B0B26), 5 * dp, Offset(left + wheel * dp, y(28f)))
        if (mood.dark) lights(left + 58 * dp, 28f)
    }

    private fun train(mood: Mood) = with(on) {
        val left = x(.4f)
        drawLine(mood.near, Offset(0f, y(24f)), Offset(area.width, y(24f)), 12 * dp)
        drawLine(Color.White, Offset(0f, y(29f)), Offset(area.width, y(29f)), 1.5f * dp, alpha = .5f)
        for (car in 0..2) box(left + car * 53 * dp, 30f, 50f, Mode.TRAIN.color(), Ink)
        if (mood.dark) lights(left + 156 * dp, 30f)
    }

    private fun ferry(mood: Mood) = with(on) {
        val left = x(.5f)
        drawRect(mood.near, Offset(0f, y(34f)), Size(area.width, 34 * dp))
        drawLine(Color.White, Offset(0f, y(33f)), Offset(area.width, y(33f)), 1.5f * dp, alpha = .5f)
        box(left + 20 * dp, 42f, 56f, Color.White, Ink)
        drawPath(Path().apply { moveTo(left, y(46f)); lineTo(left + 104 * dp, y(46f)); lineTo(left + 90 * dp, y(28f)); lineTo(left + 10 * dp, y(28f)); close() }, Mode.FERRY.color())
    }

    private fun clouds(color: Color) = with(on) {
        for ((left, right) in listOf(-.08f to .42f, .5f to 1.1f)) {
            val width = x(right - left)
            fun at(part: Float) = x(left) + width * part
            drawPath(Path().apply {
                moveTo(at(0f), low)
                cubicTo(at(0f), y(22f), at(.09f), y(24f), at(.14f), y(26f))
                cubicTo(at(.18f), y(44f), at(.36f), y(46f), at(.42f), y(32f))
                cubicTo(at(.5f), y(46f), at(.7f), y(46f), at(.76f), y(26f))
                cubicTo(at(.88f), y(32f), at(1f), y(20f), at(1f), low); close()
            }, color)
        }
    }

    /** Houses around a big building with a dome, which is the Parliament in Budapest and a town hall everywhere else. */
    private fun skyline(mood: Mood, city: String) = with(on) {
        val window = if (mood.dark) Lamp else mood.low
        val ground = 12f
        fun house(left: Float, width: Float, height: Float, color: Color, roof: Float = 0f) {
            drawRect(color, Offset(left, y(ground + height)), Size(width * dp, height * dp))
            if (roof > 0) drawPath(Path().apply { moveTo(left - 2 * dp, y(ground + height)); lineTo(left + width / 2 * dp, y(ground + height + roof)); lineTo(left + (width + 2) * dp, y(ground + height)); close() }, color)
        }
        fun windows(left: Float, columns: Int, rows: Int, bottom: Float, skip: Int = 0) {
            for (c in 0 until columns) for (r in 0 until rows) if (skip == 0 || (c * 3 + r * 5) % skip != 0)
                drawRect(window, Offset(left + (5 + c * 10) * dp, y(ground + bottom + r * 14 + 6)), Size(3 * dp, 6 * dp))
        }
        // The houses in the back, from edge to edge.
        listOf(30f, 44f, 26f, 38f, 52f, 34f, 46f, 28f, 40f, 32f).forEachIndexed { i, height -> house(x(i / 10f), area.width / 10 / dp + 1, height, mood.far, if (i % 3 == 1) 12f else 0f) }
        val middle = x(if (city == "Budapest") .54f else .5f)
        val left = middle - 82 * dp
        val near = mood.near
        if (city == "Budapest") {
            house(left, 164f, 38f, near)
            for ((at, height) in listOf(8f to 18f, 38f to 10f, 116f to 10f, 146f to 18f)) house(left + at * dp, 9f, 38f + height, near, 16f)
            windows(left, 6, 2, 8f)
            windows(left + 104 * dp, 6, 2, 8f)
        } else {
            house(left, 52f, 34f, near, 14f)
            house(left + 112 * dp, 52f, 30f, near)
            house(left + 128 * dp, 14f, 56f, near, 22f)
            house(left + 50 * dp, 64f, 40f, near)
            windows(left + 2 * dp, 4, 2, 6f, 4)
            windows(left + 118 * dp, 4, 1, 8f)
        }
        drawPath(Path().apply {
            moveTo(middle - 21 * dp, y(ground + 38)); lineTo(middle - 21 * dp, y(ground + 54)); cubicTo(middle - 21 * dp, y(ground + 72), middle - 9 * dp, y(ground + 82), middle, y(ground + 86))
            cubicTo(middle + 9 * dp, y(ground + 82), middle + 21 * dp, y(ground + 72), middle + 21 * dp, y(ground + 54)); lineTo(middle + 21 * dp, y(ground + 38)); close()
        }, near)
        drawRect(near, Offset(middle - dp, y(ground + 104)), Size(2 * dp, 20 * dp))
        drawRect(near, Offset(0f, y(ground)), Size(area.width, ground * dp))
    }
}
