package layover.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import layover.Mode

/** Colours of the journey itself, the same everywhere in the app. */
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

private val Light = lightColorScheme(
    primary = Color(0xFF17324D), onPrimary = Color.White,
    primaryContainer = Color(0xFFD5E3F1), onPrimaryContainer = Color(0xFF0D2236),
    secondary = Color(0xFF8A5A00), onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFE3B5), onSecondaryContainer = Color(0xFF2D1D00),
    background = Color(0xFFF7F6F2), onBackground = Color(0xFF1A1E22),
    surface = Color(0xFFF7F6F2), onSurface = Color(0xFF1A1E22),
    surfaceVariant = Color(0xFFE6E5DF), onSurfaceVariant = Color(0xFF50575E),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White, surfaceContainer = Color(0xFFF0EFEA),
    surfaceContainerHigh = Color(0xFFEBEAE4), surfaceContainerHighest = Color(0xFFE6E5DF),
    outline = Color(0xFF7B828A), outlineVariant = Color(0xFFD3D3CC),
)
private val Dark = darkColorScheme(
    primary = Color(0xFFA9CBEB), onPrimary = Color(0xFF0D2236),
    primaryContainer = Color(0xFF27435F), onPrimaryContainer = Color(0xFFD5E3F1),
    secondary = Color(0xFFF2BC66), onSecondary = Color(0xFF2D1D00),
    secondaryContainer = Color(0xFF5B3D05), onSecondaryContainer = Color(0xFFFFE3B5),
    background = Color(0xFF10161C), onBackground = Color(0xFFE2E5E8),
    surface = Color(0xFF10161C), onSurface = Color(0xFFE2E5E8),
    surfaceVariant = Color(0xFF2B333B), onSurfaceVariant = Color(0xFFB3BBC3),
    surfaceContainerLowest = Color(0xFF0B1014), surfaceContainerLow = Color(0xFF1A2128), surfaceContainer = Color(0xFF1E262D),
    surfaceContainerHigh = Color(0xFF273038), surfaceContainerHighest = Color(0xFF313B44),
    outline = Color(0xFF89929B), outlineVariant = Color(0xFF3A444D),
)

/** A quiet track, so the chosen part stands out. */
@Composable
fun sliderColors(): SliderColors = SliderDefaults.colors(
    inactiveTrackColor = MaterialTheme.colorScheme.outlineVariant,
    activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent,
)

@Composable
fun LayoverTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val route = if (dark) RouteColors(Color(0xFFF2BC66), Color(0xFF7CC9A0), Color(0xFF7FB4E6), Color(0xFF3A444D))
    else RouteColors(Color(0xFFE09A2D), Color(0xFF3B8560), Color(0xFF2F6DA8), Color(0xFFD3D3CC))
    CompositionLocalProvider(LocalRouteColors provides route) {
        MaterialTheme(colorScheme = if (dark) Dark else Light, content = content)
    }
}
