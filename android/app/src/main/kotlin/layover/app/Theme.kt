package layover.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import layover.Mode

/** Colours of the journey itself. Nothing else in the app has them, so that amber always means a bus and blue a flight. */
@Immutable
data class RouteColors(val bus: Color, val train: Color, val flight: Color, val pause: Color) {
    fun of(mode: Mode): Color = when (mode) {
        Mode.BUS -> bus
        Mode.TRAIN -> train
        Mode.FLIGHT -> flight
        Mode.TRANSFER -> pause
    }
}

val LocalRouteColors = staticCompositionLocalOf { RouteColors(Color.Unspecified, Color.Unspecified, Color.Unspecified, Color.Unspecified) }

private val Ink = Color(0xFF17324D) // as on the icon

/** Ink on white. The tertiary colour is for what needs care, such as little time to change. */
private val Light = lightColorScheme(
    primary = Ink, onPrimary = Color.White,
    primaryContainer = Color(0xFFCFE0EF), onPrimaryContainer = Color(0xFF0E2438),
    secondary = Color(0xFF45607A), onSecondary = Color.White,
    secondaryContainer = Color(0xFFDDE8F1), onSecondaryContainer = Ink,
    tertiary = Color(0xFFAC3717), onTertiary = Color.White,
    background = Color(0xFFEEF2F5), onBackground = Color(0xFF13283B),
    surface = Color(0xFFEEF2F5), onSurface = Color(0xFF13283B),
    surfaceVariant = Color(0xFFDDE4EA), onSurfaceVariant = Color(0xFF4E6275),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White, surfaceContainer = Color(0xFFF7F9FB),
    surfaceContainerHigh = Color(0xFFF7F9FB), surfaceContainerHighest = Color(0xFFDDE4EA),
    outline = Color(0xFF75889A), outlineVariant = Color(0xFFD3DCE4),
    inverseSurface = Ink, inverseOnSurface = Color.White, inversePrimary = Color(0xFFF7C96B),
)

/** Paper on ink. */
private val Dark = darkColorScheme(
    primary = Color(0xFFF3EFE4), onPrimary = Color(0xFF0D1824),
    primaryContainer = Color(0xFF2B4C6C), onPrimaryContainer = Color(0xFFF2F6FA),
    secondary = Color(0xFFA9C2D8), onSecondary = Color(0xFF0D1824),
    secondaryContainer = Color(0xFF263F57), onSecondaryContainer = Color(0xFFE6EEF6),
    tertiary = Color(0xFFFFAB94), onTertiary = Color(0xFF3B0F04),
    background = Color(0xFF0D1824), onBackground = Color(0xFFEAEFF4),
    surface = Color(0xFF0D1824), onSurface = Color(0xFFEAEFF4),
    surfaceVariant = Color(0xFF22364A), onSurfaceVariant = Color(0xFFA6B7C7),
    surfaceContainerLowest = Color(0xFF09121B), surfaceContainerLow = Color(0xFF152637), surfaceContainer = Color(0xFF182B3E),
    surfaceContainerHigh = Color(0xFF1C3146), surfaceContainerHighest = Color(0xFF22364A),
    outline = Color(0xFF7C91A5), outlineVariant = Color(0xFF2B4054),
    inverseSurface = Color(0xFFF3EFE4), inverseOnSurface = Color(0xFF0D1824), inversePrimary = Color(0xFF1C5A94),
)

private val Barlow = FontFamily(
    Font(R.font.barlow_regular), Font(R.font.barlow_medium, FontWeight.Medium), Font(R.font.barlow_semibold, FontWeight.SemiBold),
)
val Narrow = FontFamily(Font(R.font.barlow_semi_condensed_semibold, FontWeight.SemiBold))

private fun style(size: Int, line: Int, weight: FontWeight = FontWeight.Normal, family: FontFamily = Barlow) =
    TextStyle(fontFamily = family, fontWeight = weight, fontSize = size.sp, lineHeight = line.sp)

private fun headline(size: Int, line: Int) = style(size, line, FontWeight.SemiBold, Narrow)

private val Type = Typography(
    displayLarge = headline(60, 64), displayMedium = headline(52, 56), displaySmall = headline(46, 50),
    headlineLarge = headline(36, 42), headlineMedium = headline(32, 38), headlineSmall = headline(28, 32),
    titleLarge = headline(23, 28), titleMedium = style(17, 24, FontWeight.SemiBold), titleSmall = style(15, 20, FontWeight.SemiBold),
    bodyLarge = style(17, 24), bodyMedium = style(15, 21), bodySmall = style(14, 19),
    labelLarge = style(16, 20, FontWeight.SemiBold), labelMedium = style(14, 18, FontWeight.Medium), labelSmall = style(12, 16, FontWeight.Medium),
)

@Composable
fun LayoverTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val route = if (dark) RouteColors(Color(0xFFF7B844), Color(0xFF69D2A0), Color(0xFF62B2F5), Color(0xFF55708A))
    else RouteColors(Color(0xFFC27400), Color(0xFF23875A), Color(0xFF1C71C0), Color(0xFF9FB1C1))
    CompositionLocalProvider(LocalRouteColors provides route) {
        MaterialTheme(if (dark) Dark else Light, shapes = Shapes(medium = RoundedCornerShape(18.dp)), typography = Type, content = content)
    }
}
