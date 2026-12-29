package layover.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The night sky, which is also what's written on anything light. */
val Ink = Color(0xFF14143F)

/** The bus's yellow, for what stands out. */
val Lamp = Color(0xFFFFD75E)

/** A red that white can be read on, and that stands out by day and by night. */
private val LastSeats = Color(0xFFD91E2E)

/** By day. The tertiary colour is for what needs care, such as little time to change, and the error colour for the last seats. */
private val Light = lightColorScheme(
    primary = Color(0xFF2E2F80), onPrimary = Color.White,
    primaryContainer = Lamp, onPrimaryContainer = Ink,
    secondary = Color(0xFF55568A), onSecondary = Color.White,
    secondaryContainer = Color(0xFFDDDDF6), onSecondaryContainer = Ink,
    tertiary = Color(0xFFA8301B), onTertiary = Color.White,
    error = LastSeats, onError = Color.White,
    background = Color(0xFFEFEFFA), onBackground = Ink,
    surface = Color(0xFFEFEFFA), onSurface = Ink,
    surfaceVariant = Color(0xFFDEDEF0), onSurfaceVariant = Color(0xFF53547C),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White, surfaceContainer = Color(0xFFF7F7FD),
    surfaceContainerHigh = Color(0xFFF7F7FD), surfaceContainerHighest = Color(0xFFDEDEF0),
    outline = Color(0xFF7B7CA6), outlineVariant = Color(0xFFD2D2E8),
    inverseSurface = Ink, inverseOnSurface = Color.White, inversePrimary = Lamp,
)

/** By night. */
private val Dark = darkColorScheme(
    primary = Lamp, onPrimary = Ink,
    primaryContainer = Lamp, onPrimaryContainer = Ink,
    secondary = Color(0xFFB9BAEA), onSecondary = Ink,
    secondaryContainer = Color(0xFF3D3E93), onSecondaryContainer = Color.White,
    tertiary = Color(0xFFFFB9A6), onTertiary = Color(0xFF3B0F04),
    error = LastSeats, onError = Color.White,
    background = Ink, onBackground = Color.White,
    surface = Ink, onSurface = Color.White,
    surfaceVariant = Color(0xFF33347A), onSurfaceVariant = Color(0xFFCBCCF0),
    surfaceContainerLowest = Color(0xFF0E0E30), surfaceContainerLow = Color(0xFF26276A), surfaceContainer = Color(0xFF26276A),
    surfaceContainerHigh = Color(0xFF2B2C72), surfaceContainerHighest = Color(0xFF33347A),
    outline = Color(0xFF8E8FCB), outlineVariant = Color(0xFF3F4090),
    inverseSurface = Color(0xFFF1F1FC), inverseOnSurface = Ink, inversePrimary = Color(0xFF2E2F80),
)

/** News that's good is green, and the rest has the colour for what needs care. */
val News.color: Color
    @Composable get() = when {
        !good -> MaterialTheme.colorScheme.tertiary
        MaterialTheme.colorScheme.onSurface.luminance() > .5f -> Color(0xFF8BE8C0)
        else -> Color(0xFF0A5A38)
    }

/** One file holds all the weights. */
@OptIn(ExperimentalTextApi::class)
private val Urbanist = FontFamily(
    listOf(FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold, FontWeight.ExtraBold).map { weight ->
        Font(R.font.urbanist, weight, variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)))
    },
)

private fun style(size: Int, line: Int, weight: FontWeight = FontWeight.Medium) =
    TextStyle(fontFamily = Urbanist, fontWeight = weight, fontSize = size.sp, lineHeight = line.sp)

private fun headline(size: Int, line: Int) = style(size, line, FontWeight.ExtraBold)

private val Type = Typography(
    displayLarge = headline(60, 64), displayMedium = headline(52, 56), displaySmall = headline(46, 50),
    headlineLarge = headline(36, 42), headlineMedium = headline(30, 36), headlineSmall = style(25, 30, FontWeight.Bold),
    titleLarge = style(22, 28, FontWeight.Bold), titleMedium = style(17, 23, FontWeight.Bold), titleSmall = style(15, 20, FontWeight.Bold),
    bodyLarge = style(17, 24, FontWeight.SemiBold), bodyMedium = style(16, 22), bodySmall = style(15, 20),
    labelLarge = style(16, 20, FontWeight.Bold), labelMedium = style(14, 18, FontWeight.SemiBold), labelSmall = style(13, 16, FontWeight.SemiBold),
)

@Composable
fun LayoverTheme(content: @Composable () -> Unit) {
    MaterialTheme(if (isSystemInDarkTheme()) Dark else Light, shapes = Shapes(medium = RoundedCornerShape(20.dp)), typography = Type, content = content)
}
