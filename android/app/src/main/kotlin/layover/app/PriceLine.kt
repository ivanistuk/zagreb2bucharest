package layover.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.time.Duration
import java.time.ZoneId

/** How a price has moved from the first check to the last one, which has a dot. The lowest price is at the bottom. */
@Composable
fun PriceLine(prices: List<Price>, club: Boolean, modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier.clearAndSetSemantics {}) {
        val dot = 4.dp.toPx()
        val all = prices.map { it.of(club) }
        val start = prices.first().time
        val whole = Duration.between(start, prices.last().time).toMillis().coerceAtLeast(1).toFloat()
        val points = prices.map { price ->
            val up = (price.of(club) - all.min()) / (all.max() - all.min()).coerceAtLeast(.01)
            Offset(dot + (size.width - 2 * dot) * Duration.between(start, price.time).toMillis() / whole, dot + (size.height - 2 * dot) * (1 - up.toFloat()))
        }
        scale(if (layoutDirection == LayoutDirection.Rtl) -1f else 1f, 1f) {
            val line = Path().apply { points.forEachIndexed { i, at -> if (i == 0) moveTo(at.x, at.y) else lineTo(at.x, at.y) } }
            drawPath(line, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            drawCircle(color, dot, points.last())
        }
    }
}

/** The same with days and prices. */
@Composable
fun PriceHistory(prices: List<Price>, club: Boolean) {
    val zone = ZoneId.systemDefault()
    val (first, last) = prices.first().time.atZone(zone) to prices.last().time.atZone(zone)
    val sameDay = first.toLocalDate() == last.toLocalDate()
    Panel {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("How the price has moved", style = MaterialTheme.typography.bodyLarge)
            PriceLine(prices, club, Modifier.fillMaxWidth().height(56.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                for (time in listOf(first, last)) Text(
                    if (sameDay) time.time() else time.toLocalDate().dayAndMonth(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // Lines of about the same length, so that a date doesn't end up on its own.
            Text(prices.extremes(club, zone), style = MaterialTheme.typography.bodySmall.copy(lineBreak = LineBreak.Heading), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
